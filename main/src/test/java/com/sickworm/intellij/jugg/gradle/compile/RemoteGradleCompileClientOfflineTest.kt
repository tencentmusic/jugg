package com.sickworm.intellij.jugg.gradle.compile

import com.intellij.openapi.diagnostic.Logger
import com.jcraft.jsch.ChannelShell
import com.jcraft.jsch.JSch
import com.jcraft.jsch.Session
import com.sickworm.intellij.jugg.JuggException
import com.sickworm.intellij.jugg.ide.bean.JuggGradleCompileOptions
import com.sickworm.intellij.jugg.ide.bean.SyncMode
import com.sickworm.intellij.jugg.platform.IPlatformApi
import com.sickworm.intellij.jugg.platform.PlatformApi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mockito.Mockito
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.assertFailsWith

class RemoteGradleCompileClientOfflineTest {

    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun `executeRemoteCommand decodes multi-byte UTF-8 lines cleanly`() {
        val projectDir = folder.newFolder("utf8-proj")
        val session = mock<Session>()
        val receivedLines = mutableListOf<String>()
        val markerRegex = Regex("__JUGG_REMOTE_COMMAND_[0-9a-f]+__=")
        val replies = configureFakeShell(session) { sent, out ->
            val marker = markerRegex.find(sent)?.value
            if (marker != null) {
                out.write("构建完成: 成功\n".toByteArray(Charsets.UTF_8))
                out.write("${marker}0\n".toByteArray(Charsets.UTF_8))
                out.flush()
            }
        }

        val client = RemoteGradleCompileClient(projectDir, logger = mock<Logger>())
        client.terminalOutputListener = object : IGradleCompileClient.TerminalOutputListener {
            override fun onOutput(line: String, isNeedPrint: Boolean) {
                receivedLines += line
            }

            override fun onOutputErr(line: String) = Unit
        }

        Mockito.mockConstruction(JSch::class.java) { jsch, _ ->
            whenever(jsch.getSession(any(), any(), any())).thenReturn(session)
        }.use {
            try {
                val code = client.executeRemoteCommand(baseOptions(), "echo-utf8")
                assertEquals(0, code)
                assertTrue("Expected decoded UTF-8 line in $receivedLines", receivedLines.any { it.contains("构建完成: 成功") })
            } finally {
                client.dispose()
                replies.close()
            }
        }
    }

    @Test
    fun `cancelAction sends Ctrl+C to active remote command and returns ERROR_CANCELED`() {
        val projectDir = folder.newFolder("cancel-proj")
        val session = mock<Session>()
        val commandStarted = CountDownLatch(1)
        val sawCtrlC = CountDownLatch(1)
        val markerRegex = Regex("__JUGG_REMOTE_COMMAND_[0-9a-f]+__=")
        var activeMarker: String? = null
        val replies = configureFakeShell(session) { sent, out ->
            markerRegex.find(sent)?.value?.let { marker ->
                activeMarker = marker
                commandStarted.countDown()
            }
            if (sent.contains("\u0003")) {
                sawCtrlC.countDown()
                val marker = activeMarker ?: return@configureFakeShell
                out.write("${marker}130\n".toByteArray())
                out.flush()
            }
        }

        val client = RemoteGradleCompileClient(projectDir, logger = mock<Logger>())
        Mockito.mockConstruction(JSch::class.java) { jsch, _ ->
            whenever(jsch.getSession(any(), any(), any())).thenReturn(session)
        }.use {
            val cancelThread = Thread {
                if (commandStarted.await(5, TimeUnit.SECONDS)) {
                    client.cancelAction(true)
                }
            }
            cancelThread.start()
            try {
                val result = client.executeRemoteCommand(baseOptions(), "long-running-cmd")
                assertTrue("Expected Ctrl+C byte 0x03 to be written to remote shell", sawCtrlC.await(5, TimeUnit.SECONDS))
                assertEquals(IGradleCompileClient.Error.ERROR_CANCELED, result)
            } finally {
                cancelThread.join(2000)
                client.dispose()
                replies.close()
            }
        }
    }

    @Test
    fun `login discovers only readable PEM private keys from dot-ssh and config while skipping pub and known_hosts`() {
        val fakeHome = folder.newFolder("fake-home")
        val sshDir = File(fakeHome, ".ssh").apply { mkdirs() }
        val validKey = File(sshDir, "id_ed25519").apply { writeText("-----BEGIN OPENSSH PRIVATE KEY-----\nabc") }
        File(sshDir, "id_ed25519.pub").apply { writeText("ssh-ed25519 AAAA") }
        File(sshDir, "known_hosts").apply { writeText("host ssh-rsa AAAA") }
        File(sshDir, "not_a_key").apply { writeText("plain text without leading dash") }
        val customKey = File(fakeHome, "custom_rsa").apply { writeText("-----BEGIN RSA PRIVATE KEY-----\nxyz") }
        File(sshDir, "config").writeText("Host dev\n    IdentityFile ~/custom_rsa\n")

        val oldHome = System.getProperty("user.home")
        System.setProperty("user.home", fakeHome.absolutePath)
        val addedKeys = mutableListOf<String>()
        val session = mock<Session>()
        val replies = configureFakeShell(session) { _, _ -> }
        val client = RemoteGradleCompileClient(folder.newFolder("key-proj"), logger = mock<Logger>())
        try {
            Mockito.mockConstruction(JSch::class.java) { jsch, _ ->
                whenever(jsch.getSession(any(), any(), any())).thenReturn(session)
                doAnswer {
                    addedKeys += it.getArgument<String>(0)
                    null
                }.whenever(jsch).addIdentity(any<String>())
            }.use {
                val options = baseOptions(password = "")
                client.login(options)
            }
            assertEquals(setOf(validKey.absolutePath, customKey.absolutePath), addedKeys.toSet())
        } finally {
            System.setProperty("user.home", oldHome)
            client.dispose()
            replies.close()
        }
    }

    @Test
    fun `fetchClasspathResult retries transient rsync SSH auth failure and normalizes non-canceled channel close`() {
        val projectDir = folder.newFolder("rsync-retry-proj")
        val session = mock<Session>()
        val replies = configureFakeShell(session) { _, _ -> }
        var invokeCalls = 0

        Mockito.mockConstruction(JSch::class.java) { jsch, _ ->
            whenever(jsch.getSession(any(), any(), any())).thenReturn(session)
        }.use {
            Mockito.mockConstruction(CmdExecutor::class.java) { executor, _ ->
                whenever(executor.invoke(any(), anyOrNull(), anyOrNull())).thenAnswer { invocation ->
                    val cmd = invocation.getArgument<ISshCommand>(0)
                    if (cmd !is RsyncFetchClasspathCommand) {
                        return@thenAnswer 0
                    }
                    invokeCalls++
                    val collector = invocation.getArgument<MutableList<String>?>(2)
                    if (invokeCalls == 1) {
                        collector?.add("Permission denied (publickey,password).")
                        255
                    } else {
                        // RESULT_CHANNEL_CLOSED while not canceled normalizes to SUCCESS.
                        IGradleCompileClient.Error.RESULT_CHANNEL_CLOSED
                    }
                }
            }.use {
                val client = RemoteGradleCompileClient(projectDir, logger = mock<Logger>())
                try {
                    val options = baseOptions(remoteSyncPath = "/remote")
                    client.login(options)
                    val resultDir = client.fetchClasspathResult(emptyList())
                    assertNotNull(resultDir)
                    assertEquals(2, invokeCalls)
                } finally {
                    client.dispose()
                    replies.close()
                }
            }
        }
    }

    @Test
    fun `resolveRemoteSyncPath resolves relative path via remote HOME and fails when HOME is invalid`() {
        val projectDir = folder.newFolder("resolve-home-proj")
        val sessionOk = mock<Session>()
        val repliesOk = configureFakeShell(sessionOk) { sent, out ->
            if (sent.contains("RemoteHome:")) {
                out.write("(Jugg) RemoteHome: /home/builder\n".toByteArray())
                out.write("(Jugg) SimpleSshCommand result: 0\n".toByteArray())
                out.flush()
            }
        }
        val optionsOk = baseOptions(remoteSyncPath = "work/jugg")
        whenever(optionsOk.resolvedRemoteSyncPath).thenReturn(null)
        Mockito.mockConstruction(JSch::class.java) { jsch, _ ->
            whenever(jsch.getSession(any(), any(), any())).thenReturn(sessionOk)
        }.use {
            Mockito.mockConstruction(CmdExecutor::class.java) { executor, _ ->
                whenever(executor.invoke(any(), anyOrNull(), anyOrNull())).thenReturn(0)
            }.use {
                val clientOk = RemoteGradleCompileClient(projectDir, logger = mock<Logger>())
                try {
                    clientOk.login(optionsOk)
                    assertNotNull(clientOk.fetchClasspathResult(emptyList()))
                    verify(optionsOk).resolvedRemoteSyncPath = "/home/builder/work/jugg"
                } finally {
                    clientOk.dispose()
                    repliesOk.close()
                }
            }
        }

        val sessionBad = mock<Session>()
        val repliesBad = configureFakeShell(sessionBad) { sent, out ->
            if (sent.contains("RemoteHome:")) {
                out.write("(Jugg) RemoteHome: relative-not-valid\n".toByteArray())
                out.write("(Jugg) SimpleSshCommand result: 0\n".toByteArray())
                out.flush()
            }
        }
        val clientBad = RemoteGradleCompileClient(projectDir, logger = mock<Logger>())
        val optionsBad = baseOptions(remoteSyncPath = "work/jugg")
        Mockito.mockConstruction(JSch::class.java) { jsch, _ ->
            whenever(jsch.getSession(any(), any(), any())).thenReturn(sessionBad)
        }.use {
            try {
                clientBad.login(optionsBad)
                assertFailsWith<JuggException> {
                    clientBad.fetchClasspathResult(emptyList())
                }
            } finally {
                clientBad.dispose()
                repliesBad.close()
            }
        }
    }

    @Test
    fun `summarizeRemoteEnvironmentVariables preserves allowlisted values and redacts secret values`() {
        val summary = summarizeRemoteEnvironmentVariables(
            "JAVA_HOME=/opt/jdk17; PATH=/usr/bin:/bin; API_TOKEN=super-secret; HTTP_PROXY=http://user:pass@host",
        )
        assertTrue(summary.contains("JAVA_HOME=/opt/jdk17"))
        assertTrue(summary.contains("PATH=(configured)"))
        assertTrue(summary.contains("otherVariables=[API_TOKEN, HTTP_PROXY]"))
        assertTrue(summary.contains("otherCount=2"))
        assertFalse(summary.contains("super-secret"))
        assertFalse(summary.contains("user:pass"))
    }

    @Test
    fun `executeRemoteCommand with allowInteractiveAuth false fails fast without showing auth dialog`() {
        val fakeHome = folder.newFolder("empty-home")
        val oldHome = System.getProperty("user.home")
        val oldPlatform = runCatching { PlatformApi.impl }.getOrNull()
        var dialogInvoked = false
        PlatformApi.impl = mock<IPlatformApi>().also { api ->
            whenever(api.showUserAndPasswordInputDialog(any(), anyOrNull(), any(), anyOrNull(), anyOrNull())).thenAnswer {
                dialogInvoked = true
                "should-never-be-called"
            }
        }
        System.setProperty("user.home", fakeHome.absolutePath)
        val client = RemoteGradleCompileClient(folder.newFolder("no-auth-proj"), logger = mock<Logger>())
        try {
            val error = assertFailsWith<JuggException> {
                client.executeRemoteCommand(
                    juggGradleCompileOptions = baseOptions(password = ""),
                    command = "pwd",
                    allowInteractiveAuth = false,
                )
            }
            assertFalse("Interactive auth dialog must not be invoked", dialogInvoked)
            assertTrue(error.message.orEmpty().contains("Non-interactive remote authentication"))
        } finally {
            System.setProperty("user.home", oldHome)
            if (oldPlatform != null) {
                PlatformApi.impl = oldPlatform
            }
            client.dispose()
        }
    }

    @Test
    fun `executeRemoteCommand suppresses shell bootstrap noise and passes connectTimeoutMs`() {
        val projectDir = folder.newFolder("clean-output-proj")
        val session = mock<Session>()
        val receivedLines = mutableListOf<String>()
        val markerRegex = Regex("__JUGG_REMOTE_COMMAND_[0-9a-f]+__=")
        val replies = configureFakeShell(session) { sent, out ->
            val marker = markerRegex.find(sent)?.value
            if (marker != null) {
                out.write("user-cmd-stdout\n".toByteArray(Charsets.UTF_8))
                out.write("${marker}0\n".toByteArray(Charsets.UTF_8))
                out.flush()
            }
        }

        val client = RemoteGradleCompileClient(projectDir, logger = mock<Logger>())
        client.terminalOutputListener = object : IGradleCompileClient.TerminalOutputListener {
            override fun onOutput(line: String, isNeedPrint: Boolean) {
                if (isNeedPrint) {
                    receivedLines += line
                }
            }

            override fun onOutputErr(line: String) = Unit
        }

        Mockito.mockConstruction(JSch::class.java) { jsch, _ ->
            whenever(jsch.getSession(any(), any(), any())).thenReturn(session)
        }.use {
            try {
                val code = client.executeRemoteCommand(
                    juggGradleCompileOptions = baseOptions(),
                    command = "echo user-cmd-stdout",
                    allowInteractiveAuth = false,
                    connectTimeoutMs = 5_000,
                )
                assertEquals(0, code)
                verify(session).connect(5_000)
                assertEquals(listOf("user-cmd-stdout"), receivedLines)
            } finally {
                client.dispose()
                replies.close()
            }
        }
    }

    private fun baseOptions(
        password: String = "password",
        remoteSyncPath: String = "/remote",
    ): JuggGradleCompileOptions = mock<JuggGradleCompileOptions>().also { options ->
        whenever(options.remoteSshPassword).thenReturn(password)
        whenever(options.remoteSshUser).thenReturn("user")
        whenever(options.remoteSshIp).thenReturn("host")
        whenever(options.remoteSshPort).thenReturn(22)
        whenever(options.httpProxyIp).thenReturn("")
        whenever(options.httpProxyPort).thenReturn(0)
        whenever(options.environmentVariables).thenReturn("")
        whenever(options.remoteSyncPath).thenReturn(remoteSyncPath)
        whenever(options.finalRemoteSyncPath).thenReturn(remoteSyncPath)
        whenever(options.remoteProjectPath).thenReturn("/remote/project")
        whenever(options.remoteSyncRootRsyncPath).thenReturn("user@host:/remote/")
        whenever(options.remoteToLocalRootRsyncPath).thenReturn("/tmp/classpath/")
        whenever(options.remoteToLocalSyncClasspathPath).thenReturn("/tmp/classpath/project")
        whenever(options.syncMode).thenReturn(SyncMode.RSYNC_SIMPLE)
    }

    private fun configureFakeShell(
        session: Session,
        onFlush: (sent: String, out: PipedOutputStream) -> Unit,
    ): PipedOutputStream {
        val shell = mock<ChannelShell>()
        whenever(session.getConfig("PubkeyAcceptedAlgorithms")).thenReturn("ssh-ed25519")
        whenever(session.isConnected).thenReturn(true)
        whenever(session.openChannel("shell")).thenReturn(shell)
        val input = PipedInputStream(64 * 1024)
        val replies = PipedOutputStream(input)
        replies.write("(Jugg) ShellReady result: 0\n".toByteArray())
        replies.flush()
        whenever(shell.inputStream).thenReturn(input)
        whenever(shell.outputStream).thenReturn(object : ByteArrayOutputStream() {
            override fun flush() {
                val sent = toString(Charsets.UTF_8.name())
                reset()
                if (sent.contains("ShellEchoDisabled")) {
                    replies.write("(Jugg) ShellEchoDisabled result: 0\n".toByteArray())
                    replies.flush()
                }
                onFlush(sent, replies)
            }
        })
        whenever(shell.isConnected).thenReturn(true)
        whenever(shell.isClosed).thenReturn(false)
        return replies
    }
}
