package com.sickworm.intellij.jugg.ai.mcp.actions

import com.intellij.openapi.diagnostic.Logger
import com.sickworm.intellij.jugg.ai.mcp.McpErrorCode
import com.sickworm.intellij.jugg.ai.mcp.McpToolStatus
import com.sickworm.intellij.jugg.ai.mcp.RunLogCollector
import com.sickworm.intellij.jugg.ai.mcp.TestMcpRuntime
import com.sickworm.intellij.jugg.compiler.BuildTarget
import com.sickworm.intellij.jugg.compiler.ForceGradleCompileHelper
import com.sickworm.intellij.jugg.compiler.RemoteCommandExecutionResult
import com.sickworm.intellij.jugg.compiler.RemoteCommandTargetResolution
import com.sickworm.intellij.jugg.deploy.IDeployTargetManager
import com.sickworm.intellij.jugg.gradle.compile.RemoteCommandExecutor
import com.sickworm.intellij.jugg.ide.bean.SyncMode
import com.sickworm.intellij.jugg.ide.logic.IJuggConfigurationRunner
import com.sickworm.intellij.jugg.project.runtime.CliRunConfiguration
import com.sickworm.intellij.jugg.project.runtime.JuggPathManager
import com.sickworm.intellij.jugg.project.runtime.toCompileOptions
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mockito.Mockito

class RemoteCommandMcpToolActionTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `blank command or reason returns INVALID_PARAMS without resolving target`() {
        var resolveCalled = false
        val runtime = runtimeWithHelper(object : FakeForceGradleCompileHelper() {
            override fun resolveRemoteCommandTarget(): RemoteCommandTargetResolution {
                resolveCalled = true
                return RemoteCommandTargetResolution(available = true, target = "dev@host:22", remoteProjectPath = "/work")
            }
        })

        val blankCmd = RemoteCommandMcpToolAction().execute(
            mapOf("projectDir" to "/tmp/demo", "command" to "   ", "reason" to "inspect"),
            runtime,
        )
        assertEquals(McpToolStatus.ERROR, blankCmd.status)
        assertEquals(McpErrorCode.INVALID_PARAMS, blankCmd.errorCode)

        val blankReason = RemoteCommandMcpToolAction().execute(
            mapOf("projectDir" to "/tmp/demo", "command" to "ls -la", "reason" to "  "),
            runtime,
        )
        assertEquals(McpToolStatus.ERROR, blankReason.status)
        assertEquals(McpErrorCode.INVALID_PARAMS, blankReason.errorCode)
        assertFalse(resolveCalled)
    }

    @Test
    fun `out-of-range or non-integer timeoutSeconds returns INVALID_PARAMS`() {
        val runtime = runtimeWithHelper(remoteHelper())
        for (invalidTimeout in listOf<Any>(4, 601, 10.5, "30")) {
            val result = RemoteCommandMcpToolAction().execute(
                mapOf(
                    "projectDir" to "/tmp/demo",
                    "command" to "pwd",
                    "reason" to "check cwd",
                    "timeoutSeconds" to invalidTimeout,
                ),
                runtime,
            )
            assertEquals("timeoutSeconds=$invalidTimeout", McpToolStatus.ERROR, result.status)
            assertEquals("timeoutSeconds=$invalidTimeout", McpErrorCode.INVALID_PARAMS, result.errorCode)
        }
    }

    @Test
    fun `local project rejects before asking for confirmation`() {
        var executeCalled = false
        val runtime = runtimeWithHelper(object : FakeForceGradleCompileHelper() {
            override fun resolveRemoteCommandTarget(): RemoteCommandTargetResolution {
                return RemoteCommandTargetResolution(
                    available = false,
                    errorMessage = "remote-command failed. Reason: current run configuration is not remote compile.",
                )
            }

            override fun executeRemoteCommand(command: String, timeoutSeconds: Int): RemoteCommandExecutionResult {
                executeCalled = true
                throw AssertionError("executeRemoteCommand must not be called on local project")
            }
        })

        val result = RemoteCommandMcpToolAction().execute(
            mapOf("projectDir" to "/tmp/demo", "command" to "pwd", "reason" to "check host"),
            runtime,
        )

        assertEquals(McpToolStatus.ERROR, result.status)
        assertEquals(McpErrorCode.INTERNAL_ERROR, result.errorCode)
        assertEquals(
            "remote-command failed. Reason: current run configuration is not remote compile.",
            result.message,
        )
        assertFalse(executeCalled)
    }

    @Test
    fun `error message never duplicates remote-command failed prefix`() {
        val runtime = runtimeWithHelper(remoteHelper(onExecute = { _, _ ->
            RemoteCommandExecutionResult(
                exitCode = -1,
                timedOut = false,
                target = "dev@10.0.0.2:2222",
                remoteProjectPath = "/workspace/demo",
                errorMessage = "remote-command failed. Reason: Jugg run configuration not found.",
            )
        }))

        val result = RemoteCommandMcpToolAction().execute(
            mapOf(
                "projectDir" to "/tmp/demo",
                "command" to "pwd",
                "reason" to "check",
                "confirm" to true,
            ),
            runtime,
        )

        assertEquals(McpToolStatus.ERROR, result.status)
        assertEquals("remote-command failed. Reason: Jugg run configuration not found.", result.message)
    }

    @Test
    fun `omitted or false confirm returns CONFIRMATION_REQUIRED without executing or leaking credentials`() {
        var executeCalled = false
        val helper = remoteHelper(onExecute = { _, _ ->
            executeCalled = true
            throw AssertionError("executeRemoteCommand must not run without confirm=true")
        })
        val runtime = runtimeWithHelper(helper)

        for (args in listOf(
            mapOf("projectDir" to "/tmp/demo", "command" to "  git status  ", "reason" to "  inspect repo  "),
            mapOf("projectDir" to "/tmp/demo", "command" to "git status", "reason" to "inspect repo", "confirm" to false),
        )) {
            val result = RemoteCommandMcpToolAction().execute(args, runtime)

            assertEquals(McpToolStatus.ERROR, result.status)
            assertEquals(McpErrorCode.CONFIRMATION_REQUIRED, result.errorCode)
            @Suppress("UNCHECKED_CAST")
            val data = result.data as Map<String, Any?>
            assertEquals("git status", data["command"])
            assertEquals("inspect repo", data["reason"])
            assertEquals("dev@10.0.0.2:2222", data["target"])
            assertEquals("/workspace/demo", data["remoteProjectPath"])
            assertEquals(mapOf("confirm" to true), data["requiredArgument"])
            @Suppress("UNCHECKED_CAST")
            val confirmation = data["confirmation"] as Map<String, Any?>
            assertEquals(RemoteCommandMcpToolAction.CONFIRMATION_TITLE, confirmation["title"])
            assertEquals(RemoteCommandMcpToolAction.CONFIRMATION_CONFIRM_LABEL, confirmation["confirmLabel"])
            assertEquals(RemoteCommandMcpToolAction.CONFIRMATION_CANCEL_LABEL, confirmation["cancelLabel"])
            val confirmationMsg = confirmation["message"] as String
            assertTrue(confirmationMsg.contains("dev@10.0.0.2:2222"))
            assertTrue(confirmationMsg.contains("/workspace/demo"))
            assertTrue(confirmationMsg.contains("git status"))
            assertTrue(confirmationMsg.contains("inspect repo"))
            assertFalse(data.containsKey("password"))
            assertFalse(confirmationMsg.contains("super-secret"))
        }
        assertFalse(executeCalled)
    }

    @Test
    fun `confirm true executes command and returns OK with captured detail on exit code 0`() {
        var capturedCommand: String? = null
        var capturedTimeout: Int? = null
        val runtime = runtimeWithHelper(remoteHelper(onExecute = { cmd, timeout ->
            capturedCommand = cmd
            capturedTimeout = timeout
            RemoteCommandExecutionResult(
                exitCode = 0,
                timedOut = false,
                target = "dev@10.0.0.2:2222",
                remoteProjectPath = "/workspace/demo",
                output = "line1\nline2",
            )
        }))

        val result = RemoteCommandMcpToolAction().execute(
            mapOf(
                "projectDir" to "/tmp/demo",
                "command" to "  ls -la  ",
                "reason" to "inspect workspace",
                "confirm" to true,
                "timeoutSeconds" to 45.0,
            ),
            runtime,
        )

        assertEquals("ls -la", capturedCommand)
        assertEquals(45, capturedTimeout)
        assertEquals(McpToolStatus.OK, result.status)
        assertNull(result.errorCode)
        @Suppress("UNCHECKED_CAST")
        val data = result.data as Map<String, Any?>
        assertEquals(0, data["exitCode"])
        assertEquals("dev@10.0.0.2:2222", data["target"])
        assertEquals("/workspace/demo", data["remoteProjectPath"])
        assertEquals("line1\nline2", data["detail"])
        assertEquals("line1\nline2".length, data["detailLength"])
        assertNull(data["timedOut"])
    }

    @Test
    fun `non-zero exit code returns INTERNAL_ERROR with exitCode and output`() {
        val runtime = runtimeWithHelper(remoteHelper(onExecute = { _, _ ->
            RemoteCommandExecutionResult(
                exitCode = 2,
                timedOut = false,
                target = "dev@10.0.0.2:2222",
                remoteProjectPath = "/workspace/demo",
                output = "ls: cannot access '/missing'",
            )
        }))

        val result = RemoteCommandMcpToolAction().execute(
            mapOf(
                "projectDir" to "/tmp/demo",
                "command" to "ls /missing",
                "reason" to "check path",
                "confirm" to true,
            ),
            runtime,
        )

        assertEquals(McpToolStatus.ERROR, result.status)
        assertEquals(McpErrorCode.INTERNAL_ERROR, result.errorCode)
        assertTrue(result.message.contains("exit") || result.message.contains("2"))
        @Suppress("UNCHECKED_CAST")
        val data = result.data as Map<String, Any?>
        assertEquals(2, data["exitCode"])
        assertEquals("ls: cannot access '/missing'", data["detail"])
    }

    @Test
    fun `timeout returns INTERNAL_ERROR with timedOut flag and partial output`() {
        val runtime = runtimeWithHelper(remoteHelper(onExecute = { _, timeout ->
            RemoteCommandExecutionResult(
                exitCode = -1002,
                timedOut = true,
                target = "dev@10.0.0.2:2222",
                remoteProjectPath = "/workspace/demo",
                output = "partial stdout",
                errorMessage = "Remote command timed out after ${timeout}s.",
            )
        }))

        val result = RemoteCommandMcpToolAction().execute(
            mapOf(
                "projectDir" to "/tmp/demo",
                "command" to "sleep 60",
                "reason" to "reproduce hang",
                "confirm" to true,
                "timeoutSeconds" to 10,
            ),
            runtime,
        )

        assertEquals(McpToolStatus.ERROR, result.status)
        assertEquals(McpErrorCode.INTERNAL_ERROR, result.errorCode)
        assertTrue(result.message.contains("timed out after 10s"))
        @Suppress("UNCHECKED_CAST")
        val data = result.data as Map<String, Any?>
        assertEquals(true, data["timedOut"])
        assertEquals("partial stdout", data["detail"])
    }

    @Test
    fun `large output is truncated with log artifact`() {
        val largeOutput = buildString {
            repeat(500) { idx -> append("output line $idx with padding text 0123456789\n") }
        }
        val runtime = runtimeWithHelper(remoteHelper(onExecute = { _, _ ->
            RemoteCommandExecutionResult(
                exitCode = 0,
                timedOut = false,
                target = "dev@10.0.0.2:2222",
                remoteProjectPath = "/workspace/demo",
                output = largeOutput,
            )
        }))

        val result = RemoteCommandMcpToolAction().execute(
            mapOf(
                "projectDir" to "/tmp/demo",
                "command" to "cat big.log",
                "reason" to "inspect log",
                "confirm" to true,
            ),
            runtime,
        )

        assertEquals(McpToolStatus.OK, result.status)
        @Suppress("UNCHECKED_CAST")
        val data = result.data as Map<String, Any?>
        assertEquals(true, data["detailTruncated"])
        assertTrue(result.artifacts.any { it.type == "log" && it.path.isNotBlank() })
    }

    @Test
    fun `executor target resolution validates remote configuration and redacts password`() {
        val executor = RemoteCommandExecutor(Logger.getInstance("RemoteCommandExecutorTest"))
        val projectDir = tempFolder.newFolder("proj")
        val pathManager = JuggPathManager(projectDir)

        assertFalse(executor.resolveTarget(null).available)

        val localOptions = CliRunConfiguration(
            id = "00000000-0000-0000-0000-000000000001",
            name = "app",
            generatedBy = "test",
            generatedAt = 0L,
            moduleName = "app",
            variant = "debug",
            buildTarget = BuildTarget.APP,
            compileCommand = "./gradlew :app:assembleDebug",
            outputApkName = "app-debug.apk",
            isRemoteCompile = false,
        ).toCompileOptions(pathManager)
        val localRes = executor.resolveTarget(localOptions)
        assertFalse(localRes.available)
        assertTrue(localRes.errorMessage.orEmpty().contains("not remote compile"))

        val remoteOptions = localOptions.copy(
            isRemoteCompile = true,
            remoteSshUser = "builder",
            remoteSshIp = "10.1.2.3",
            remoteSshPort = 2200,
            remoteSshPassword = "top-secret-password",
            localToRemoteSyncPath = projectDir.parentFile.absolutePath,
            remoteSyncPath = "/remote/root",
        )
        val remoteRes = executor.resolveTarget(remoteOptions)
        assertTrue(remoteRes.available)
        assertEquals("builder@10.1.2.3:2200", remoteRes.target)
        assertTrue(remoteRes.remoteProjectPath.orEmpty().startsWith("/remote/root/"))
        assertFalse(remoteRes.toString().contains("top-secret-password"))

        assertEquals(
            "auth failed with [REDACTED] and [REDACTED]",
            RemoteCommandExecutor.redactSecret(
                "auth failed with top-secret-password and top-secret-password",
                "top-secret-password",
            ),
        )
        assertEquals("unchanged", RemoteCommandExecutor.redactSecret("unchanged", ""))

        // Non-RSYNC_SIMPLE must reject localToRemoteSyncPath that is not parent of projectRootPath.
        val unrelatedDir = tempFolder.newFolder("unrelated")
        val invalidParentOptions = remoteOptions.copy(
            syncMode = SyncMode.RSYNC,
            localToRemoteSyncPath = unrelatedDir.absolutePath,
        )
        val invalidParentRes = executor.resolveTarget(invalidParentOptions)
        assertFalse(invalidParentRes.available)
        assertTrue(invalidParentRes.errorMessage.orEmpty().contains("must be the parent of project path"))

        // RSYNC_SIMPLE does not require localToRemoteSyncPath to be the parent.
        val rsyncSimpleOptions = invalidParentOptions.copy(syncMode = SyncMode.RSYNC_SIMPLE)
        assertTrue(executor.resolveTarget(rsyncSimpleOptions).available)
    }

    @Test
    fun `RunLogCollector handles null message on warn and info without NPE`() {
        val collector = RunLogCollector()
        val exceptionWithoutMessage = RuntimeException()
        collector.warn(null, exceptionWithoutMessage)
        collector.info(null, exceptionWithoutMessage)
        collector.error(null, exceptionWithoutMessage)
        val logs = collector.getAllLogs()
        assertTrue(logs.contains("[WARN] java.lang.RuntimeException"))
        assertTrue(logs.contains("[INFO] java.lang.RuntimeException"))
        assertTrue(logs.contains("[ERROR] java.lang.RuntimeException"))
    }

    private fun remoteHelper(
        onExecute: (String, Int) -> RemoteCommandExecutionResult = { _, _ ->
            RemoteCommandExecutionResult(0, false, "dev@10.0.0.2:2222", "/workspace/demo")
        },
    ): ForceGradleCompileHelper = object : FakeForceGradleCompileHelper() {
        override fun resolveExecutionType(): String = "remote"

        override fun resolveRemoteCommandTarget(): RemoteCommandTargetResolution {
            return RemoteCommandTargetResolution(
                available = true,
                target = "dev@10.0.0.2:2222",
                remoteProjectPath = "/workspace/demo",
            )
        }

        override fun executeRemoteCommand(command: String, timeoutSeconds: Int): RemoteCommandExecutionResult {
            return onExecute(command, timeoutSeconds)
        }
    }

    private fun runtimeWithHelper(helper: ForceGradleCompileHelper): TestMcpRuntime {
        return object : TestMcpRuntime() {
            override val logger: Logger = Logger.getInstance("RemoteCommandMcpToolActionTest")
            override val deployTargetManager: IDeployTargetManager = Mockito.mock(IDeployTargetManager::class.java)
            override val forceGradleCompileHelper: ForceGradleCompileHelper = helper
            override val juggConfigurationRunner: IJuggConfigurationRunner = FakeJuggConfigurationRunner()
        }
    }
}
