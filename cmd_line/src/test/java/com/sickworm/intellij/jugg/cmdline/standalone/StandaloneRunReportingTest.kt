package com.sickworm.intellij.jugg.cmdline.standalone

import com.intellij.openapi.diagnostic.Logger
import com.sickworm.intellij.jugg.ai.mcp.IMcpRuntime
import com.sickworm.intellij.jugg.ai.mcp.McpToolStatus
import com.sickworm.intellij.jugg.ai.mcp.actions.CleanReinstallApkMcpToolAction
import com.sickworm.intellij.jugg.cmdline.SettingsFileRule
import com.sickworm.intellij.jugg.compiler.*
import com.sickworm.intellij.jugg.deploy.LastChangedDeployRegistry
import com.sickworm.intellij.jugg.deploy.api.IDevice
import com.sickworm.intellij.jugg.deploy.instrument.AndroidTestRunSpec
import com.sickworm.intellij.jugg.deploy.run.DeployOptions
import com.sickworm.intellij.jugg.deploy.run.DeployTaskResult
import com.sickworm.intellij.jugg.deploy.run.JuggDeployData
import com.sickworm.intellij.jugg.deploy.run.JuggDeployerHelper
import com.sickworm.intellij.jugg.ide.bean.JuggGradleCompileOptions
import com.sickworm.intellij.jugg.ide.bean.JuggSettings
import com.sickworm.intellij.jugg.logger.JuggLogger
import com.sickworm.intellij.jugg.project.info.JuggProjectInfo
import com.sickworm.intellij.jugg.project.info.ModuleInfo
import com.sickworm.intellij.jugg.project.runtime.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mockito.Mockito
import org.mockito.Answers
import java.io.File
import kotlin.test.*

/** Protects file reporting across the standalone compile/deploy boundary. */
class StandaloneRunReportingTest {
    @get:Rule val settingsFileRule = SettingsFileRule()
    @get:Rule val temporary = TemporaryFolder()

    @Test fun `compile reports actual successful inputs without deployment`() {
        val fixture = Fixture()
        val result = fixture.runner.runFirstConfiguration(true, true, false)
        assertTrue(result.isSuccess, result.errorMessage)
        assertEquals(listOf("src/Changed.kt"), result.runResult?.compiledFiles)
        assertEquals(emptyList(), result.runResult?.deployedFiles)
    }

    @Test fun `deploy reports newly committed files`() {
        val fixture = Fixture()
        fixture.recordDeploy = true
        val result = fixture.runner.runFirstConfiguration(true, false, false)
        assertTrue(result.isSuccess, result.errorMessage)
        assertEquals(listOf("src/Changed.kt"), result.runResult?.compiledFiles)
        assertEquals(listOf("src/Changed.kt"), result.runResult?.deployedFiles)
    }

    @Test fun `empty round does not report the previous deployment`() {
        val fixture = Fixture()
        LastChangedDeployRegistry.INSTANCE.record(fixture.project.path, listOf(fixture.source))
        fixture.compileResult = CompileTaskResult.incrementalSuccess(CompileResult(
            CompileTask(emptyList(), fixture.project, CompileStatusHolder.DEFAULT), emptyList(), emptyList(),
        ))
        val result = fixture.runner.runFirstConfiguration(true, false, false)
        assertTrue(result.isSuccess, result.errorMessage)
        assertEquals(emptyList(), result.runResult?.compiledFiles)
        assertEquals(emptyList(), result.runResult?.deployedFiles)
    }

    @Test fun `failed deployment preserves compilation details without claiming deployed files`() {
        val fixture = Fixture()
        fixture.recordDeploy = true
        fixture.deploySuccess = false
        val result = fixture.runner.runFirstConfiguration(true, false, false)
        assertFalse(result.isSuccess)
        assertEquals(listOf("src/Changed.kt"), result.runResult?.compiledFiles)
        assertEquals(emptyList(), result.runResult?.deployedFiles)
    }

    @Test fun `device exception preserves successful compile and reports final failure`() {
        val fixture = Fixture()
        fixture.deviceFailure = IllegalStateException("device lookup failed")
        val result = fixture.runner.runFirstConfiguration(true, false, false)
        assertFalse(result.isSuccess)
        assertEquals(true, result.runResult?.isCompileSuccess)
        assertEquals(listOf("src/Changed.kt"), result.runResult?.compiledFiles)
        assertEquals(emptyList(), result.runResult?.deployedFiles)
        assertEquals("device lookup failed", result.runResult?.failedReason)
        assertEquals(result.runResult, fixture.finishedResult)
        assertEquals(result.runResult, fixture.reportedResult)
    }

    @Test fun `failed deploy reaches failure reporting boundary`() {
        val fixture = Fixture()
        fixture.deploySuccess = false
        val result = fixture.runner.runFirstConfiguration(true, false, false)
        assertEquals(result.runResult, fixture.reportedResult)
        assertEquals(true, fixture.reportEligible)
    }

    @Test fun `diagnostic reporting failure preserves successful run`() {
        val fixture = Fixture()
        fixture.reportingFailure = IllegalStateException("config unavailable")
        val result = fixture.runner.runFirstConfiguration(true, true, false)
        assertTrue(result.isSuccess)
        assertEquals(listOf("src/Changed.kt"), result.runResult?.compiledFiles)
        assertEquals(result.runResult, fixture.finishedResult)
    }

    @Test fun `standalone consumes the pending clean reinstall marker`() {
        val fixture = Fixture()
        ForceGradleCompileHelper.isCleanAndReinstallNextTime = true
        try {
            val result = fixture.runner.runFirstConfiguration(true, false, false)
            assertTrue(result.isSuccess, result.errorMessage)
            assertFalse(ForceGradleCompileHelper.isCleanAndReinstallNextTime)
            assertTrue(fixture.deployRequests.single().isCleanReinstall)
            assertTrue(fixture.runner.runFirstConfiguration(true, false, false).isSuccess)
            assertFalse(fixture.deployRequests.last().isCleanReinstall)
        } finally {
            ForceGradleCompileHelper.isCleanAndReinstallNextTime = false
        }
    }

    @Test fun `MCP clean reinstall scopes the request to the selected serial and preserves incremental deploy`() {
        val fixture = Fixture()
        val runtime = Mockito.mock(IMcpRuntime::class.java)
        Mockito.`when`(runtime.projectDir).thenReturn(fixture.project.path)
        Mockito.`when`(runtime.compileLatestLogPath).thenReturn(fixture.project.resolve("compile.log").path)
        Mockito.`when`(runtime.juggConfigurationRunner).thenReturn(fixture.runner)
        Mockito.`when`(runtime.forceGradleCompileHelper).thenReturn(fixture.gradleHelper)
        val result = CleanReinstallApkMcpToolAction().execute(
            mapOf("projectDir" to fixture.project.path, "serial" to "selected-device"), runtime,
        )

        assertEquals(McpToolStatus.OK, result.status, result.message)
        assertEquals("selected-device", fixture.requestedSerial)
        assertTrue(fixture.deployRequests.single().isCleanReinstall)
        assertFalse(fixture.deployRequests.single().isInstall)
        assertFalse(ForceGradleCompileHelper.isCleanAndReinstallNextTime)
    }

    @Test fun `standalone forwards enabled custom apk sign and install scripts to deploy options`() {
        val fixture = Fixture()
        val base = fixture.store.loadCurrent()!!
        val compileOptions = base.toCompileOptions(fixture.paths).copy(
            enableCustomApkInstallScript = true,
            customApkInstallScript = "./scripts/install_system_apk.sh",
            enableCustomApkSignScript = true,
            customApkSignScript = "./scripts/sign_apk.sh",
        )
        val updated = CliRunConfigurationGenerator.fromCompileOptions(
            base,
            compileOptions,
            JuggProjectInfo(emptyMap(), agpR8Classpath = null),
        )
        fixture.store.save(updated)
        fixture.store.select(updated.id)

        val result = fixture.runner.runFirstConfiguration(true, false, false)

        assertTrue(result.isSuccess, result.errorMessage)
        assertEquals("./scripts/install_system_apk.sh", fixture.deployRequests.single().customApkInstallScript)
        assertEquals("./scripts/sign_apk.sh", fixture.deployRequests.single().customApkSignScript)
    }

    @Test fun `standalone progress indicator propagates gradle output and compile status text`() {
        val fixture = Fixture()
        val options = fixture.store.loadCurrent()!!.toCompileOptions(fixture.paths)
        val handler = StandaloneCompileUiHandler(
            options = options,
            isSkipDeploy = false,
            isAlwaysRestartApp = true,
            isRpcMode = true,
            targetDeviceSerial = null,
            isForceGradleCompile = false,
            logger = Mockito.mock(Logger::class.java),
        )

        handler.updateIndicatorText("Start gradle compiling...")
        assertEquals("Start gradle compiling...", handler.indicatorText)

        val parser = handler.createOutputParser()
        parser.onOutput("[Jugg] RsyncSyncFileCommand exec start", isNeedPrint = false)
        assertEquals("Syncing files to remote...", handler.indicatorText)

        parser.onOutput("[Jugg] CompileProjectCommand exec start", isNeedPrint = false)
        assertEquals("Compiling project...", handler.indicatorText)

        parser.onOutput("> Task :app:compileDebugKotlin", isNeedPrint = false)
        assertEquals("Executed :app:compileDebugKotlin...", handler.indicatorText)

        val statusHolder = handler.createCompileStatusHolder()
        val f1 = CompileFile(CompileFile.Type.Kotlin, File("A.kt"), File("src"), ModuleInfo.virtualModule)
        val f2 = CompileFile(CompileFile.Type.Kotlin, File("B.kt"), File("src"), ModuleInfo.virtualModule)
        statusHolder.setCompileFiles(listOf(f1, f2))
        assertEquals("Compiling files (1/2)...", handler.indicatorText)
        statusHolder.onFilesCompiled(listOf(f1))
        assertEquals("Compiling files (2/2)...", handler.indicatorText)
    }

    @Test fun `mcp meta softTimeoutMs returns running promptly with indicator and get-compile-status wakes on change`() {
        val indicator = java.util.concurrent.atomic.AtomicReference("Start gradle compiling...")
        val fixture = Fixture()
        val releaseCompile = java.util.concurrent.CountDownLatch(1)
        fixture.compileHandlers.add {
            releaseCompile.await(5, java.util.concurrent.TimeUnit.SECONDS)
            fixture.compileResult
        }
        val runner = object : com.sickworm.intellij.jugg.ide.logic.IJuggConfigurationRunner by fixture.runner {
            override val currentIndicatorText: String get() = indicator.get()
        }
        val runtime = Mockito.mock(IMcpRuntime::class.java)
        Mockito.`when`(runtime.projectDir).thenReturn(fixture.project.path)
        Mockito.`when`(runtime.compileLatestLogPath).thenReturn(fixture.project.resolve("compile.log").path)
        Mockito.`when`(runtime.juggConfigurationRunner).thenReturn(runner)
        Mockito.`when`(runtime.forceGradleCompileHelper).thenReturn(fixture.gradleHelper)

        val invoker = com.sickworm.intellij.jugg.ai.mcp.McpToolInvoker(fixture.project.path, runtime)
        try {
            val triggerStart = System.currentTimeMillis()
            val triggerResp = invoker.invokeMcp(
                com.sickworm.intellij.jugg.ai.mcp.McpJsonRpcRequest(
                    id = 1,
                    method = com.sickworm.intellij.jugg.ai.mcp.McpJsonRpc.Method.ToolsCall,
                    params = mapOf(
                        "name" to "compile",
                        "arguments" to mapOf("projectDir" to fixture.project.path),
                        "_meta" to mapOf("softTimeoutMs" to 80),
                    ),
                )
            )
            val triggerElapsed = System.currentTimeMillis() - triggerStart
            assertTrue(triggerElapsed < 1_000L, "expected _meta.softTimeoutMs to avoid 25s wait, elapsed=$triggerElapsed")

            val triggerStructured = (triggerResp.result as com.sickworm.intellij.jugg.ai.mcp.McpToolCallResult).structuredContent
            @Suppress("UNCHECKED_CAST")
            val triggerData = triggerStructured["data"] as Map<String, Any?>
            assertEquals(false, triggerData["isFinal"])
            assertEquals("running", triggerData["status"])
            @Suppress("UNCHECKED_CAST")
            assertEquals("Start gradle compiling...", (triggerData["indicator"] as? Map<String, Any?>)?.get("text"))
            val jobId = triggerData["jobId"] as String

            val updater = Thread {
                Thread.sleep(120L)
                indicator.set("Configured :app...")
            }
            updater.start()

            val pollStart = System.currentTimeMillis()
            val pollResp = invoker.invokeMcp(
                com.sickworm.intellij.jugg.ai.mcp.McpJsonRpcRequest(
                    id = 2,
                    method = com.sickworm.intellij.jugg.ai.mcp.McpJsonRpc.Method.ToolsCall,
                    params = mapOf(
                        "name" to "get-compile-status",
                        "arguments" to mapOf(
                            "projectDir" to fixture.project.path,
                            "jobId" to jobId,
                            "waitTimeoutMs" to 4_000,
                        ),
                    ),
                )
            )
            val pollElapsed = System.currentTimeMillis() - pollStart
            updater.join()

            val pollStructured = (pollResp.result as com.sickworm.intellij.jugg.ai.mcp.McpToolCallResult).structuredContent
            @Suppress("UNCHECKED_CAST")
            val pollData = pollStructured["data"] as Map<String, Any?>
            assertEquals("running", pollData["status"])
            @Suppress("UNCHECKED_CAST")
            assertEquals("Configured :app...", (pollData["indicator"] as? Map<String, Any?>)?.get("text"))
            assertTrue(pollElapsed < 1_500L, "expected get-compile-status wakeup on indicator change, elapsed=$pollElapsed")
        } finally {
            releaseCompile.countDown()
        }
    }

    @Test fun `standalone omits disabled custom apk scripts from deploy options`() {
        val fixture = Fixture()
        val base = fixture.store.loadCurrent()!!
        val compileOptions = base.toCompileOptions(fixture.paths).copy(
            enableCustomApkInstallScript = false,
            customApkInstallScript = "./scripts/install_system_apk.sh",
            enableCustomApkSignScript = false,
            customApkSignScript = "./scripts/sign_apk.sh",
        )
        val updated = CliRunConfigurationGenerator.fromCompileOptions(
            base,
            compileOptions,
            JuggProjectInfo(emptyMap(), agpR8Classpath = null),
        )
        fixture.store.save(updated)
        fixture.store.select(updated.id)

        val result = fixture.runner.runFirstConfiguration(true, false, false)

        assertTrue(result.isSuccess, result.errorMessage)
        assertEquals("", fixture.deployRequests.single().customApkInstallScript)
        assertEquals("", fixture.deployRequests.single().customApkSignScript)
    }

    @Test fun `standalone rejects invalid customized remote sync exclude patterns before compile`() {
        val fixture = Fixture()
        val base = fixture.store.loadCurrent()!!.copy(
            remoteSyncExcludePatterns = "../escape/**",
            isRemoteSyncExcludePatternsCustomized = true,
        )
        fixture.store.save(base)
        fixture.store.select(base.id)

        val result = fixture.runner.runFirstConfiguration(true, true, false)

        assertFalse(result.isSuccess)
        assertTrue(result.errorMessage.orEmpty().contains("Remote sync exclude patterns"), result.errorMessage)
    }

    @Test fun `cross-project run detects project switch before compile and records current project afterward`() {
        val fixture = Fixture()
        val otherProject = temporary.newFolder("other-project")
        LastCompileProjectRegistry.INSTANCE.record(otherProject.path)

        val first = fixture.runner.runFirstConfiguration(true, false, false)

        assertTrue(first.isSuccess, first.errorMessage)
        assertEquals(listOf<Boolean?>(true), fixture.projectSwitchedAtCompile)
        assertFalse(LastCompileProjectRegistry.INSTANCE.detectSwitch(fixture.project.path))
        assertTrue(LastCompileProjectRegistry.INSTANCE.detectSwitch(otherProject.path))

        val second = fixture.runner.runFirstConfiguration(true, false, false)

        assertTrue(second.isSuccess, second.errorMessage)
        assertEquals(listOf<Boolean?>(true, false), fixture.projectSwitchedAtCompile)
    }

    @Test fun `unexpected compile failure still records current project in switch registry`() {
        val fixture = Fixture()
        val otherProject = temporary.newFolder("other-project-error")
        LastCompileProjectRegistry.INSTANCE.record(otherProject.path)
        fixture.compileHandlers.add { throw IllegalStateException("compile boom") }

        val result = fixture.runner.runFirstConfiguration(true, false, false)

        assertFalse(result.isSuccess)
        assertEquals(true, fixture.projectSwitchedOnStart)
        assertFalse(LastCompileProjectRegistry.INSTANCE.detectSwitch(fixture.project.path))
    }

    @Test fun `deploy error auto-falls back to gradle compile once when setting is enabled`() {
        val fixture = Fixture()
        JuggSettings.isAutoFallbackToGradleWhenDeployError = true
        fixture.compileHandlers.add { fixture.compileResult }
        fixture.compileHandlers.add { CompileTaskResult(true, true, false, 0) }
        fixture.deployResults.add(DeployTaskResult(
            isSuccess = false, costTime = 0, isCanFallback = true,
            deployType = JuggDeployData.DeployType.HOT_RELOAD, failedReason = "hot reload failed",
        ))
        fixture.deployResults.add(DeployTaskResult(
            isSuccess = true, costTime = 0, deployType = JuggDeployData.DeployType.INSTALL,
        ))

        val result = fixture.runner.runFirstConfiguration(true, false, false)

        assertTrue(result.isSuccess, result.errorMessage)
        assertEquals(listOf(false, true), fixture.compileForceGradleFlags)
        assertEquals(1, fixture.initAfterFullBuildCount)
        assertEquals(listOf(false, true), fixture.deployRequests.map { it.isInstall })
        assertEquals(true, result.runResult?.isGradleCompile)
        assertEquals(true, result.runResult?.isCompileSuccess)
        assertEquals(true, result.runResult?.isDeploySuccess)
        assertEquals(false, result.runResult?.isNeedResetHasRun)
        assertEquals(emptyList(), result.runResult?.compiledFiles)
    }

    @Test fun `deploy error auto-fallback does not loop when fallback deploy also fails`() {
        val fixture = Fixture()
        JuggSettings.isAutoFallbackToGradleWhenDeployError = true
        fixture.compileHandlers.add { fixture.compileResult }
        fixture.compileHandlers.add { CompileTaskResult(true, true, false, 0) }
        fixture.deployResults.add(DeployTaskResult(
            isSuccess = false, costTime = 0, isCanFallback = true,
            deployType = JuggDeployData.DeployType.HOT_RELOAD, failedReason = "hot reload failed",
        ))
        fixture.deployResults.add(DeployTaskResult(
            isSuccess = false, costTime = 0, isCanFallback = true,
            deployType = JuggDeployData.DeployType.INSTALL, failedReason = "install failed",
        ))

        val result = fixture.runner.runFirstConfiguration(true, false, false)

        assertEquals(listOf(false, true), fixture.compileForceGradleFlags)
        assertEquals(true, result.runResult?.isGradleCompile)
        assertEquals(true, result.runResult?.isCompileSuccess)
        assertEquals(false, result.runResult?.isDeploySuccess)
        assertEquals(true, result.runResult?.isNeedResetHasRun)
        assertEquals("install failed", result.runResult?.failedReason)
    }

    @Test fun `exception during fallback compile does not inherit previous incremental compile success`() {
        val fixture = Fixture()
        JuggSettings.isAutoFallbackToGradleWhenDeployError = true
        fixture.compileHandlers.add { fixture.compileResult }
        fixture.compileHandlers.add { throw IllegalStateException("fallback gradle failed") }
        fixture.deployResults.add(DeployTaskResult(
            isSuccess = false, costTime = 0, isCanFallback = true,
            deployType = JuggDeployData.DeployType.HOT_RELOAD, failedReason = "hot reload failed",
        ))

        val result = fixture.runner.runFirstConfiguration(true, false, false)

        assertFalse(result.isSuccess)
        assertEquals(listOf(false, true), fixture.compileForceGradleFlags)
        assertEquals(true, result.runResult?.isGradleCompile)
        assertEquals(false, result.runResult?.isCompileSuccess)
        assertEquals(false, result.runResult?.isDeploySuccess)
        assertEquals("fallback gradle failed", result.runResult?.failedReason)
    }

    @Test fun `deploy error does not fall back when setting is disabled or error cannot fall back`() {
        val disabled = Fixture()
        JuggSettings.isAutoFallbackToGradleWhenDeployError = false
        disabled.deployResults.add(DeployTaskResult(
            isSuccess = false, costTime = 0, isCanFallback = true,
            deployType = JuggDeployData.DeployType.HOT_RELOAD, failedReason = "hot reload failed",
        ))

        val disabledResult = disabled.runner.runFirstConfiguration(true, false, false)
        assertFalse(disabledResult.isSuccess)
        assertEquals(listOf(false), disabled.compileForceGradleFlags)

        val nonFallback = Fixture()
        JuggSettings.isAutoFallbackToGradleWhenDeployError = true
        nonFallback.deployResults.add(DeployTaskResult(
            isSuccess = false, costTime = 0, isCanFallback = false,
            deployType = JuggDeployData.DeployType.HOT_RELOAD, failedReason = "user restricted",
        ))

        val nonFallbackResult = nonFallback.runner.runFirstConfiguration(true, false, false)
        assertFalse(nonFallbackResult.isSuccess)
        assertEquals(listOf(false), nonFallback.compileForceGradleFlags)
    }

    @Test fun `no connected device resets hasRun only after gradle compile`() {
        val gradleFixture = Fixture()
        gradleFixture.compileResult = CompileTaskResult(true, true, false, 0)
        gradleFixture.targetDevices = emptyList()

        val gradleResult = gradleFixture.runner.runFirstConfiguration(true, false, false)

        assertEquals(true, gradleResult.runResult?.isGradleCompile)
        assertEquals(true, gradleResult.runResult?.isCompileSuccess)
        assertEquals(false, gradleResult.runResult?.isDeploySuccess)
        assertEquals(true, gradleResult.runResult?.isNeedResetHasRun)
        assertEquals(true, gradleFixture.finishedResult?.isNeedResetHasRun)
        assertEquals("No device found. Stop installing.", gradleResult.runResult?.failedReason)

        val incrementalFixture = Fixture()
        incrementalFixture.targetDevices = emptyList()

        val incrementalResult = incrementalFixture.runner.runFirstConfiguration(true, false, false)

        assertEquals(false, incrementalResult.runResult?.isGradleCompile)
        assertEquals(false, incrementalResult.runResult?.isNeedResetHasRun)
        assertEquals("No device found. Stop deploying.", incrementalResult.runResult?.failedReason)
    }

    @Test fun `failed install deploy marks run to reset hasRun while failed hot reload and succeeded install do not`() {
        val failedGradleInstall = Fixture()
        failedGradleInstall.compileResult = CompileTaskResult(true, true, false, 0)
        failedGradleInstall.deployResults.add(DeployTaskResult(
            isSuccess = false, costTime = 0, deployType = JuggDeployData.DeployType.INSTALL, failedReason = "install failed",
        ))
        val gradleInstallResult = failedGradleInstall.runner.runFirstConfiguration(true, false, false)
        assertEquals(true, gradleInstallResult.runResult?.isNeedResetHasRun)
        assertEquals(true, failedGradleInstall.finishedResult?.isNeedResetHasRun)

        val failedRecoverInstall = Fixture()
        failedRecoverInstall.deployResults.add(DeployTaskResult(
            isSuccess = false, costTime = 0, isCanFallback = false,
            deployType = JuggDeployData.DeployType.INSTALL, failedReason = "recover install failed",
        ))
        val recoverInstallResult = failedRecoverInstall.runner.runFirstConfiguration(true, false, false)
        assertEquals(true, recoverInstallResult.runResult?.isNeedResetHasRun)

        val succeededInstall = Fixture()
        succeededInstall.compileResult = CompileTaskResult(true, true, false, 0)
        succeededInstall.deployResults.add(DeployTaskResult(
            isSuccess = true, costTime = 0, deployType = JuggDeployData.DeployType.INSTALL,
        ))
        val succeededInstallResult = succeededInstall.runner.runFirstConfiguration(true, false, false)
        assertEquals(false, succeededInstallResult.runResult?.isNeedResetHasRun)

        val failedHotReload = Fixture()
        failedHotReload.deployResults.add(DeployTaskResult(
            isSuccess = false, costTime = 0, isCanFallback = false,
            deployType = JuggDeployData.DeployType.HOT_RELOAD, failedReason = "hot reload failed",
        ))
        val hotReloadResult = failedHotReload.runner.runFirstConfiguration(true, false, false)
        assertEquals(false, hotReloadResult.runResult?.isNeedResetHasRun)
    }

    @Test fun `standalone runner captures deploy and instrumentation messages into detail without duplicates`() {
        val fixture = Fixture()
        JuggLogger.register(fixture.project.absolutePath, fixture.paths.standaloneCliLogDir)
        try {
            fixture.loggerOverride = JuggLogger.getInstance(fixture.project.absolutePath, "StandaloneRunReportingTest")
            fixture.onDeploy = { options ->
                options.compileUiHandler.onDeployUiMessage("[Device: Pixel_9 API 35] Running tests...")
                options.compileUiHandler.onDeployUiMessage("[Device: Pixel_9 API 35] Tests summary: 1 passed, 0 failed, 0 ignored")
            }

            val result = fixture.runner.runFirstConfigurationWithSpec(
                isRpcMode = true,
                isSkipDeploy = false,
                isAlwaysRestartApp = false,
                androidTestRunSpec = AndroidTestRunSpec("com.example.FooTest", "testBar"),
                buildTargetOverride = BuildTarget.ANDROID_TEST,
                targetDeviceSerial = null,
            )

            assertTrue(result.isSuccess, result.errorMessage)
            val lines = result.detail.lines()
            assertEquals(1, lines.count { it == "[INFO] [Device: Pixel_9 API 35] Running tests..." }, result.detail)
            assertEquals(
                1,
                lines.count { it == "[INFO] [Device: Pixel_9 API 35] Tests summary: 1 passed, 0 failed, 0 ignored" },
                result.detail,
            )
        } finally {
            JuggLogger.unregister(fixture.project.absolutePath)
        }
    }

    @Test fun `standalone runner shares one AndroidTestResultModel across devices only for androidTest runs`() {
        val fixture = Fixture()
        fixture.targetDevices = listOf(Mockito.mock(IDevice::class.java), Mockito.mock(IDevice::class.java))

        val testResult = fixture.runner.runFirstConfigurationWithSpec(
            isRpcMode = true,
            isSkipDeploy = false,
            isAlwaysRestartApp = false,
            androidTestRunSpec = AndroidTestRunSpec("com.example.FooTest", "testBar"),
            buildTargetOverride = BuildTarget.ANDROID_TEST,
            targetDeviceSerial = null,
        )
        assertTrue(testResult.isSuccess, testResult.errorMessage)
        assertEquals(2, fixture.deployRequests.size)
        val firstModel = fixture.deployRequests[0].androidTestResultModel
        val secondModel = fixture.deployRequests[1].androidTestResultModel
        assertNotNull(firstModel)
        assertSame(firstModel, secondModel)

        fixture.deployRequests.clear()
        val appResult = fixture.runner.runFirstConfiguration(true, false, false)
        assertTrue(appResult.isSuccess, appResult.errorMessage)
        assertEquals(listOf(null, null), fixture.deployRequests.map { it.androidTestResultModel })
    }
    private inner class Fixture {
        val project: File = temporary.newFolder()
        val source = project.resolve("src/Changed.kt")
        private val input = CompileFile(CompileFile.Type.Kotlin, source, project, Mockito.mock(ModuleInfo::class.java))
        var compileResult = CompileTaskResult.incrementalSuccess(CompileResult(
            CompileTask(listOf(input), project, CompileStatusHolder.DEFAULT), listOf(Result.success(input)), emptyList(),
        ))
        val compileHandlers = ArrayDeque<() -> CompileTaskResult>()
        val compileForceGradleFlags = mutableListOf<Boolean>()
        val projectSwitchedAtCompile = mutableListOf<Boolean?>()
        var projectSwitchedOnStart: Boolean? = null
        var initAfterFullBuildCount = 0
        var reportingFailure: Exception? = null
        var deviceFailure: Exception? = null
        var targetDevices: List<IDevice> = listOf(Mockito.mock(IDevice::class.java))
        var finishedResult: com.sickworm.intellij.jugg.compiler.ui.RunResult? = null
        var reportedResult: com.sickworm.intellij.jugg.compiler.ui.RunResult? = null
        var reportEligible: Boolean? = null
        var recordDeploy = false
        var deploySuccess = true
        var loggerOverride: Logger? = null
        var onDeploy: ((DeployOptions) -> Unit)? = null
        val deployResults = ArrayDeque<DeployTaskResult>()
        val deployRequests = mutableListOf<DeployOptions>()
        var requestedSerial: String? = null
        val paths = JuggPathManager(project)
        val store = CliRunConfigurationStore(paths).also {
            val profile = CliRunConfigurationGenerator.generateForModuleIdentity("app", "app", "debug", "app.apk")
            it.save(profile)
            it.select(profile.id)
        }
        private val compiler = Mockito.mock(JuggCompilerHelper::class.java) { call ->
            if (call.method.name == "compile") {
                val handler = call.getArgument<CompileUiHandler>(1)
                compileForceGradleFlags.add(handler.isForceGradleCompile)
                projectSwitchedAtCompile.add(projectSwitchedOnStart)
                if (compileHandlers.isNotEmpty()) compileHandlers.removeFirst().invoke() else compileResult
            } else Answers.RETURNS_DEFAULTS.answer(call)
        }
        private val deployer = Mockito.mock(JuggDeployerHelper::class.java) { call ->
            if (call.method.name == "deploy") {
                val options = call.getArgument<DeployOptions>(0)
                deployRequests.add(options)
                onDeploy?.invoke(options)
                if (recordDeploy) LastChangedDeployRegistry.INSTANCE.record(project.path, listOf(source))
                if (deployResults.isNotEmpty()) deployResults.removeFirst()
                else DeployTaskResult(deploySuccess, 0, failedReason = if (deploySuccess) null else "Deployment failed")
            } else Answers.RETURNS_DEFAULTS.answer(call)
        }
        private val targets = Mockito.mock(StandaloneDeployTargetManager::class.java) { call ->
            if (call.method.name == "getTargetDevices") {
                requestedSerial = call.getArgument(0)
                deviceFailure?.let { throw it }
                targetDevices
            }
            else Answers.RETURNS_DEFAULTS.answer(call)
        }
        private val services = Mockito.mock(StandaloneProjectServices::class.java) { call ->
            when {
                call.method.name.startsWith("initializeProject") -> StandaloneProjectInitializationResult(true, "Ready")
                call.method.name == "runProjectWriteLocked" -> (call.arguments[1] as Function0<*>).invoke()
                call.method.name == "getConfigurationStore" -> store
                call.method.name == "getPathManager" -> paths
                call.method.name == "getProjectDir" -> project
                call.method.name == "getCompilerHelper" -> compiler
                call.method.name == "getDeployerHelper" -> deployer
                call.method.name == "getDeployTargetManager" -> targets
                call.method.name == "onBuildStarted" -> {
                    projectSwitchedOnStart = call.arguments.firstOrNull() as? Boolean
                    null
                }
                call.method.name == "initAfterFullBuild" -> {
                    initAfterFullBuildCount++
                    null
                }
                call.method.name == "reportRunFailure" -> {
                    reportingFailure?.let { throw it }
                    reportedResult = call.arguments[0] as com.sickworm.intellij.jugg.compiler.ui.RunResult
                    reportEligible = call.arguments[1] as Boolean
                    null
                }
                call.method.name == "onBuildFinished" -> {
                    finishedResult = call.arguments[0] as? com.sickworm.intellij.jugg.compiler.ui.RunResult
                    null
                }
                call.method.name.startsWith("getLogKey") -> project.absolutePath
                call.method.name == "getLogger" -> loggerOverride ?: Mockito.mock(Logger::class.java)
                else -> Answers.RETURNS_DEFAULTS.answer(call)
            }
        }
        val runner = StandaloneConfigurationRunner(services, StandaloneDaemonActivity())
        val gradleHelper = StandaloneForceGradleCompileHelper(runner, store)
    }
}
