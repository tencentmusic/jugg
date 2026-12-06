package com.sickworm.intellij.jugg.cmdline.standalone

import com.intellij.openapi.diagnostic.Logger
import com.sickworm.intellij.jugg.ai.mcp.IMcpRuntime
import com.sickworm.intellij.jugg.ai.mcp.McpToolStatus
import com.sickworm.intellij.jugg.ai.mcp.actions.CleanReinstallApkMcpToolAction
import com.sickworm.intellij.jugg.compiler.*
import com.sickworm.intellij.jugg.deploy.LastChangedDeployRegistry
import com.sickworm.intellij.jugg.deploy.api.IDevice
import com.sickworm.intellij.jugg.deploy.run.DeployOptions
import com.sickworm.intellij.jugg.deploy.run.DeployTaskResult
import com.sickworm.intellij.jugg.deploy.run.JuggDeployerHelper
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

    private inner class Fixture {
        val project: File = temporary.newFolder()
        val source = project.resolve("src/Changed.kt")
        private val input = CompileFile(CompileFile.Type.Kotlin, source, project, Mockito.mock(ModuleInfo::class.java))
        var compileResult = CompileTaskResult.incrementalSuccess(CompileResult(
            CompileTask(listOf(input), project, CompileStatusHolder.DEFAULT), listOf(Result.success(input)), emptyList(),
        ))
        var reportingFailure: Exception? = null
        var deviceFailure: Exception? = null
        var finishedResult: com.sickworm.intellij.jugg.compiler.ui.RunResult? = null
        var reportedResult: com.sickworm.intellij.jugg.compiler.ui.RunResult? = null
        var reportEligible: Boolean? = null
        var recordDeploy = false
        var deploySuccess = true
        val deployRequests = mutableListOf<DeployOptions>()
        var requestedSerial: String? = null
        val paths = JuggPathManager(project)
        val store = CliRunConfigurationStore(paths).also {
            val profile = CliRunConfigurationGenerator.generateForModuleIdentity("app", "app", "debug", "app.apk")
            it.save(profile)
            it.select(profile.id)
        }
        private val compiler = Mockito.mock(JuggCompilerHelper::class.java) { call ->
            if (call.method.name == "compile") compileResult else Answers.RETURNS_DEFAULTS.answer(call)
        }
        private val deployer = Mockito.mock(JuggDeployerHelper::class.java) { call ->
            if (call.method.name == "deploy") {
                deployRequests.add(call.getArgument(0))
                if (recordDeploy) LastChangedDeployRegistry.INSTANCE.record(project.path, listOf(source))
                DeployTaskResult(deploySuccess, 0, failedReason = if (deploySuccess) null else "Deployment failed")
            } else Answers.RETURNS_DEFAULTS.answer(call)
        }
        private val targets = Mockito.mock(StandaloneDeployTargetManager::class.java) { call ->
            if (call.method.name == "getTargetDevices") {
                requestedSerial = call.getArgument(0)
                deviceFailure?.let { throw it }
                listOf(Mockito.mock(IDevice::class.java))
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
                call.method.name == "getLogger" -> Mockito.mock(Logger::class.java)
                else -> Answers.RETURNS_DEFAULTS.answer(call)
            }
        }
        val runner = StandaloneConfigurationRunner(services, StandaloneDaemonActivity())
        val gradleHelper = StandaloneForceGradleCompileHelper(runner, store)
    }
}
