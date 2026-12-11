package com.sickworm.intellij.jugg.ai.mcp.actions

import com.google.gson.JsonObject
import com.intellij.execution.ExecutionResult
import com.intellij.execution.Executor
import com.intellij.execution.configurations.RunProfile
import com.intellij.openapi.project.Project
import com.sickworm.intellij.jugg.compiler.CompileUiHandler
import com.sickworm.intellij.jugg.deploy.instrument.AndroidTestRunSpec
import com.sickworm.intellij.jugg.compiler.ForceGradleCompileHelper
import com.sickworm.intellij.jugg.compiler.GradleCompileExecutionResult
import com.sickworm.intellij.jugg.compiler.ui.RunResult
import com.sickworm.intellij.jugg.deploy.IDeployTargetManager
import com.sickworm.intellij.jugg.ide.bean.JuggGradleCompileOptions
import com.sickworm.intellij.jugg.ide.logic.IJuggConfigurationRunner
import com.sickworm.intellij.jugg.ide.logic.JuggRunInvocationResult
import com.sickworm.intellij.jugg.ai.mcp.IMcpRuntime
import com.sickworm.intellij.jugg.ai.mcp.McpToolStatus
import org.junit.After
import org.junit.Assert
import org.junit.Before
import org.junit.Test
import kotlin.system.measureTimeMillis

class GetCompileStatusMcpToolActionTest {

    @Before
    fun setUp() {
        CompileJobManager.resetForTest()
        McpAppReadyGuard.resetForTest()
    }

    @After
    fun tearDown() {
        CompileJobManager.resetForTest()
        McpAppReadyGuard.resetForTest()
    }

    @Test
    fun testSuccessDetailIsNotReturnedByGetCompileStatus() {
        CompileJobManager.softTimeoutMillisOverrideForTest = 1L
        val successDetail = "test output line"
        val runtime = runtimeWithRunner(delayMillis = 120L, detail = successDetail)
        val deployAction = CompileAndDeployMcpToolAction()
        val triggerResult = deployAction.execute(mapOf("projectDir" to "/fake/project"), runtime)
        @Suppress("UNCHECKED_CAST")
        val triggerData = triggerResult.data as Map<String, Any>
        Assert.assertEquals(false, triggerData["isFinal"])
        val jobId = triggerData["jobId"] as String

        val finalState = waitUntilTerminal(jobId)
        Assert.assertEquals("success", finalState.status)

        val getStatusAction = GetCompileStatusMcpToolAction()
        val statusResult = getStatusAction.execute(
            mapOf("projectDir" to "/fake/project", "jobId" to jobId),
            runtime,
        )

        Assert.assertEquals(McpToolStatus.OK, statusResult.status)
        @Suppress("UNCHECKED_CAST")
        val statusData = statusResult.data as Map<String, Any>
        Assert.assertEquals("success", statusData["status"])
        Assert.assertFalse(statusData.containsKey("detail"))
        Assert.assertFalse(statusData.containsKey("detailLength"))
        Assert.assertFalse(statusData.containsKey("detailTruncated"))
    }

    @Test
    fun testWaitTimeoutBlocksUntilCompileFinishes() {
        CompileJobManager.softTimeoutMillisOverrideForTest = 1L
        val runtime = runtimeWithRunner(delayMillis = 120L)
        val deployAction = CompileAndDeployMcpToolAction()
        val triggerResult = deployAction.execute(mapOf("projectDir" to "/fake/project"), runtime)
        @Suppress("UNCHECKED_CAST")
        val triggerData = triggerResult.data as Map<String, Any>
        Assert.assertEquals(false, triggerData["isFinal"])
        val jobId = triggerData["jobId"] as String

        val action = GetCompileStatusMcpToolAction()
        lateinit var resultData: Map<String, Any>
        val elapsedMs = measureTimeMillis {
            val result = action.execute(
                mapOf(
                    "projectDir" to "/fake/project",
                    "jobId" to jobId,
                    "waitTimeoutMs" to 500,
                ),
                runtime,
            )
            Assert.assertEquals(McpToolStatus.OK, result.status)
            @Suppress("UNCHECKED_CAST")
            resultData = result.data as Map<String, Any>
        }

        Assert.assertEquals("success", resultData["status"])
        Assert.assertEquals(true, resultData["isCompileSuccess"])
        Assert.assertEquals(true, resultData["isDeploySuccess"])
        Assert.assertTrue("expected blocking wait, elapsed=$elapsedMs", elapsedMs >= 80L)
    }

    @Test
    fun testRunningStatusReturnsCurrentIndicatorText() {
        CompileJobManager.softTimeoutMillisOverrideForTest = 1L
        val runtime = runtimeWithRunner(
            delayMillis = 300L,
            indicatorText = "Compiling files (3/12)...",
        )
        val deployAction = CompileAndDeployMcpToolAction()
        val triggerResult = deployAction.execute(mapOf("projectDir" to "/fake/project"), runtime)
        @Suppress("UNCHECKED_CAST")
        val triggerData = triggerResult.data as Map<String, Any>
        Assert.assertEquals(false, triggerData["isFinal"])
        val jobId = triggerData["jobId"] as String

        val action = GetCompileStatusMcpToolAction()
        val result = action.execute(
            mapOf(
                "projectDir" to "/fake/project",
                "jobId" to jobId,
                "waitTimeoutMs" to 0,
            ),
            runtime,
        )

        Assert.assertEquals(McpToolStatus.OK, result.status)
        @Suppress("UNCHECKED_CAST")
        val data = result.data as Map<String, Any>
        Assert.assertEquals("running", data["status"])
        @Suppress("UNCHECKED_CAST")
        val indicator = data["indicator"] as Map<String, Any>
        Assert.assertEquals("Compiling files (3/12)...", indicator["text"])
    }

    @Test
    fun testRequestMetaSoftTimeoutReturnsRunningPromptlyWithIndicator() {
        val runtime = runtimeWithDynamicIndicator(
            delayMillis = 1_500L,
            indicatorProvider = { "Start gradle compiling..." },
        )
        val invoker = com.sickworm.intellij.jugg.ai.mcp.McpToolInvoker(
            currentProjectDir = "/fake/project",
            runtime = runtime,
        )
        lateinit var response: com.sickworm.intellij.jugg.ai.mcp.McpJsonRpcResponse
        val elapsedMs = measureTimeMillis {
            response = invoker.invokeMcp(
                com.sickworm.intellij.jugg.ai.mcp.McpJsonRpcRequest(
                    id = 1,
                    method = com.sickworm.intellij.jugg.ai.mcp.McpJsonRpc.Method.ToolsCall,
                    params = mapOf(
                        "name" to "deploy",
                        "arguments" to mapOf("projectDir" to "/fake/project"),
                        "_meta" to mapOf("softTimeoutMs" to 80),
                    ),
                )
            )
        }

        Assert.assertTrue("expected short soft timeout from _meta, elapsed=$elapsedMs", elapsedMs < 800L)
        val structured = (response.result as com.sickworm.intellij.jugg.ai.mcp.McpToolCallResult).structuredContent
        Assert.assertEquals("OK", structured["status"])
        @Suppress("UNCHECKED_CAST")
        val data = structured["data"] as Map<String, Any?>
        Assert.assertEquals(false, data["isFinal"])
        Assert.assertEquals("running", data["status"])
        @Suppress("UNCHECKED_CAST")
        val indicator = data["indicator"] as? Map<String, Any?>
        Assert.assertEquals("Start gradle compiling...", indicator?.get("text"))
    }

    @Test
    fun testWaitTimeoutWakesUpWhenIndicatorChanges() {
        CompileJobManager.softTimeoutMillisOverrideForTest = 1L
        val currentIndicator = java.util.concurrent.atomic.AtomicReference("")
        val runtime = runtimeWithDynamicIndicator(
            delayMillis = 2_000L,
            indicatorProvider = { currentIndicator.get() },
        )
        val deployAction = CompileAndDeployMcpToolAction()
        val triggerResult = deployAction.execute(mapOf("projectDir" to "/fake/project"), runtime)
        @Suppress("UNCHECKED_CAST")
        val jobId = (triggerResult.data as Map<String, Any>)["jobId"] as String

        val updater = Thread {
            Thread.sleep(100L)
            currentIndicator.set("Configured :app...")
        }
        updater.start()

        val action = GetCompileStatusMcpToolAction()
        lateinit var data: Map<String, Any>
        val elapsedMs = measureTimeMillis {
            val result = action.execute(
                mapOf(
                    "projectDir" to "/fake/project",
                    "jobId" to jobId,
                    "waitTimeoutMs" to 3_000,
                ),
                runtime,
            )
            Assert.assertEquals(McpToolStatus.OK, result.status)
            @Suppress("UNCHECKED_CAST")
            data = result.data as Map<String, Any>
        }
        updater.join()

        Assert.assertEquals("running", data["status"])
        @Suppress("UNCHECKED_CAST")
        val indicator = data["indicator"] as? Map<String, Any>
        Assert.assertEquals("Configured :app...", indicator?.get("text"))
        Assert.assertTrue("expected early wakeup on indicator change, elapsed=$elapsedMs", elapsedMs < 1_000L)
    }

    @Test
    fun testTerminalSuccessReturnsPublicRunResultMatchingSchema() {
        CompileJobManager.softTimeoutMillisOverrideForTest = 1L
        val release = java.util.concurrent.CountDownLatch(1)
        val runtime = runtimeWithInvocation {
            release.await(5, java.util.concurrent.TimeUnit.SECONDS)
            JuggRunInvocationResult(
                isSuccess = true,
                runResult = RunResult(
                    isGradleCompile = false,
                    isCompileSuccess = true,
                    isDeploySuccess = true,
                    isCancel = false,
                    isNeedResetHasRun = false,
                    compiledFiles = listOf("/fake/project/Foo.kt"),
                    deployedFiles = listOf("/fake/project/Foo.kt"),
                ),
            )
        }
        val triggerResult = CompileAndDeployMcpToolAction().execute(mapOf("projectDir" to "/fake/project"), runtime)
        @Suppress("UNCHECKED_CAST")
        val jobId = (triggerResult.data as Map<String, Any>)["jobId"] as String

        val action = GetCompileStatusMcpToolAction()
        @Suppress("UNCHECKED_CAST")
        val runningData = action.execute(
            mapOf("projectDir" to "/fake/project", "jobId" to jobId, "waitTimeoutMs" to 0),
            runtime,
        ).data as Map<String, Any?>
        Assert.assertEquals("running", runningData["status"])
        Assert.assertFalse(runningData.containsKey("runResult"))

        release.countDown()
        val terminalResult = action.execute(
            mapOf("projectDir" to "/fake/project", "jobId" to jobId, "waitTimeoutMs" to 2_000),
            runtime,
        )
        Assert.assertEquals(McpToolStatus.OK, terminalResult.status)
        @Suppress("UNCHECKED_CAST")
        val terminalData = terminalResult.data as Map<String, Any?>
        val runResult = terminalData["runResult"] as? JsonObject
        Assert.assertNotNull("expected runResult JsonObject in terminal status: $terminalData", runResult)
        Assert.assertEquals(false, runResult!!.get("isGradleCompile").asBoolean)
        Assert.assertEquals(true, runResult.get("isCompileSuccess").asBoolean)
        Assert.assertEquals(true, runResult.get("isDeploySuccess").asBoolean)
        Assert.assertEquals(false, runResult.get("isCancel").asBoolean)
        Assert.assertEquals(false, runResult.get("isNeedResetHasRun").asBoolean)
        Assert.assertEquals(0, runResult.getAsJsonArray("errorLog").size())
        Assert.assertFalse(runResult.has("compiledFiles"))
        Assert.assertFalse(runResult.has("deployedFiles"))
        val schemaProps = action.definition.outputSchema?.properties?.get("data")?.properties
        Assert.assertTrue("expected runResult in outputSchema", schemaProps?.containsKey("runResult") == true)
    }

    @Test
    fun testTerminalInvocationFailureOmitsRunResult() {
        CompileJobManager.softTimeoutMillisOverrideForTest = 1L
        val runtime = runtimeWithInvocation {
            Thread.sleep(60L)
            JuggRunInvocationResult(
                isSuccess = false,
                runResult = RunResult(
                    isGradleCompile = false,
                    isCompileSuccess = false,
                    isDeploySuccess = false,
                    isCancel = false,
                    failedReason = "compile failed",
                ),
                errorMessage = "compile failed",
            )
        }
        val triggerResult = CompileAndDeployMcpToolAction().execute(mapOf("projectDir" to "/fake/project"), runtime)
        @Suppress("UNCHECKED_CAST")
        val jobId = (triggerResult.data as Map<String, Any>)["jobId"] as String

        val terminalResult = GetCompileStatusMcpToolAction().execute(
            mapOf("projectDir" to "/fake/project", "jobId" to jobId, "waitTimeoutMs" to 2_000),
            runtime,
        )
        Assert.assertEquals(McpToolStatus.ERROR, terminalResult.status)
        @Suppress("UNCHECKED_CAST")
        val terminalData = terminalResult.data as Map<String, Any?>
        Assert.assertEquals("failed", terminalData["status"])
        Assert.assertFalse(terminalData.containsKey("runResult"))
    }

    private fun runtimeWithInvocation(
        invocation: () -> JuggRunInvocationResult,
    ): IMcpRuntime {
        return object : com.sickworm.intellij.jugg.ai.mcp.TestMcpRuntime() {
            override val logger: com.intellij.openapi.diagnostic.Logger
                get() = com.intellij.openapi.diagnostic.Logger.getInstance("GetCompileStatusTestRuntime")

            override val deployTargetManager: IDeployTargetManager
                get() = throw UnsupportedOperationException("not used in this test")

            override val forceGradleCompileHelper: ForceGradleCompileHelper = object : ForceGradleCompileHelper() {
                override fun executeGradleCompile(autoConfirm: Boolean, useCleanAndReinstall: Boolean) {
                    throw UnsupportedOperationException("not used in this test")
                }

                override fun executeGradleCompileBlocking(autoConfirm: Boolean, useCleanAndReinstall: Boolean): GradleCompileExecutionResult {
                    throw UnsupportedOperationException("not used in this test")
                }

                override fun resolveExecutionType(): String = "local"
            }

            override val juggConfigurationRunner: IJuggConfigurationRunner = object : IJuggConfigurationRunner {
                override val isCompiling: Boolean = false
                override fun runTask(options: JuggGradleCompileOptions, compileUiHandler: CompileUiHandler, executor: Executor?, runProfile: RunProfile?, androidTestRunSpec: AndroidTestRunSpec?): ExecutionResult {
                    throw UnsupportedOperationException("not used in this test")
                }

                override fun forceReInstallNextTime() {
                    throw UnsupportedOperationException("not used in this test")
                }

                override fun runFirstConfiguration(
                    isRpcMode: Boolean,
                    isSkipDeploy: Boolean,
                    isAlwaysRestartApp: Boolean,
                ): JuggRunInvocationResult = invocation()
            }

            override fun isAppReadyDeploy(): Boolean = true
        }
    }

    private fun runtimeWithDynamicIndicator(
        delayMillis: Long,
        detail: String = "",
        indicatorProvider: () -> String,
    ): IMcpRuntime {
        return object : com.sickworm.intellij.jugg.ai.mcp.TestMcpRuntime() {
            override val logger: com.intellij.openapi.diagnostic.Logger
                get() = com.intellij.openapi.diagnostic.Logger.getInstance("GetCompileStatusTestRuntime")

            override val deployTargetManager: IDeployTargetManager
                get() = throw UnsupportedOperationException("not used in this test")

            override val forceGradleCompileHelper: ForceGradleCompileHelper = object : ForceGradleCompileHelper() {
                override fun executeGradleCompile(autoConfirm: Boolean, useCleanAndReinstall: Boolean) {
                    throw UnsupportedOperationException("not used in this test")
                }

                override fun executeGradleCompileBlocking(autoConfirm: Boolean, useCleanAndReinstall: Boolean): GradleCompileExecutionResult {
                    throw UnsupportedOperationException("not used in this test")
                }

                override fun resolveExecutionType(): String = "local"
            }

            override val juggConfigurationRunner: IJuggConfigurationRunner = object : IJuggConfigurationRunner {
                override val isCompiling: Boolean = false
                override val currentIndicatorText: String
                    get() = indicatorProvider()

                override fun runTask(options: JuggGradleCompileOptions, compileUiHandler: CompileUiHandler, executor: Executor?, runProfile: RunProfile?, androidTestRunSpec: AndroidTestRunSpec?): ExecutionResult {
                    throw UnsupportedOperationException("not used in this test")
                }

                override fun forceReInstallNextTime() {
                    throw UnsupportedOperationException("not used in this test")
                }

                override fun runFirstConfiguration(
                    isRpcMode: Boolean,
                    isSkipDeploy: Boolean,
                    isAlwaysRestartApp: Boolean,
                ): JuggRunInvocationResult {
                    Thread.sleep(delayMillis)
                    return JuggRunInvocationResult(
                        isSuccess = true,
                        runResult = RunResult(
                            isGradleCompile = false,
                            isCompileSuccess = true,
                            isDeploySuccess = true,
                            isCancel = false,
                        ),
                        detail = detail,
                    )
                }
            }

            override fun isAppReadyDeploy(): Boolean = true
        }
    }

    private fun runtimeWithRunner(
        delayMillis: Long,
        detail: String = "",
        indicatorText: String = "",
    ): IMcpRuntime {
        return object : com.sickworm.intellij.jugg.ai.mcp.TestMcpRuntime() {
            override val logger: com.intellij.openapi.diagnostic.Logger
                get() = com.intellij.openapi.diagnostic.Logger.getInstance("GetCompileStatusTestRuntime")

            override val deployTargetManager: IDeployTargetManager
                get() = throw UnsupportedOperationException("not used in this test")

            override val forceGradleCompileHelper: ForceGradleCompileHelper = object : ForceGradleCompileHelper() {
                override fun executeGradleCompile(autoConfirm: Boolean, useCleanAndReinstall: Boolean) {
                    throw UnsupportedOperationException("not used in this test")
                }

                override fun executeGradleCompileBlocking(autoConfirm: Boolean, useCleanAndReinstall: Boolean): GradleCompileExecutionResult {
                    throw UnsupportedOperationException("not used in this test")
                }

                override fun resolveExecutionType(): String = "local"
            }

            override val juggConfigurationRunner: IJuggConfigurationRunner = object : IJuggConfigurationRunner {
                override val isCompiling: Boolean = false
                override val currentIndicatorText: String
                    get() = indicatorText

                override fun runTask(options: JuggGradleCompileOptions, compileUiHandler: CompileUiHandler, executor: Executor?, runProfile: RunProfile?, androidTestRunSpec: AndroidTestRunSpec?): ExecutionResult {
                    throw UnsupportedOperationException("not used in this test")
                }

                override fun forceReInstallNextTime() {
                    throw UnsupportedOperationException("not used in this test")
                }

                override fun runFirstConfiguration(
                    isRpcMode: Boolean,
                    isSkipDeploy: Boolean,
                    isAlwaysRestartApp: Boolean,
                ): JuggRunInvocationResult {
                    Thread.sleep(delayMillis)
                    return JuggRunInvocationResult(
                        isSuccess = true,
                        runResult = RunResult(
                            isGradleCompile = false,
                            isCompileSuccess = true,
                            isDeploySuccess = true,
                            isCancel = false,
                        ),
                        detail = detail,
                    )
                }
            }

            override fun isAppReadyDeploy(): Boolean = true
        }
    }

    private fun waitUntilTerminal(jobId: String): CompileJobStatus {
        val deadline = System.currentTimeMillis() + 1_500L
        while (System.currentTimeMillis() <= deadline) {
            val state = CompileJobManager.getStatus(jobId)
            if (state.status != "running") {
                return state
            }
            Thread.sleep(20L)
        }
        return CompileJobManager.getStatus(jobId)
    }
}
