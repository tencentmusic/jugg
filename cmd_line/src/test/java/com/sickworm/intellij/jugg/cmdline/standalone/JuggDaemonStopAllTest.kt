package com.sickworm.intellij.jugg.cmdline.standalone

import com.sickworm.intellij.jugg.ai.mcp.McpLocalServer
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class JuggDaemonStopAllTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun `runStandaloneDaemon handles --stop-all in isolated root and rejects extra arguments`() {
        assertFailsWith<IllegalArgumentException> {
            runStandaloneDaemon(arrayOf("--stop-all", "--project-dir", temporaryFolder.root.absolutePath))
        }
        assertFalse(McpLocalServer.isRunning())

        val isolatedRoot = temporaryFolder.newFolder("stop-all-isolated-root")
        val foreignRoot = temporaryFolder.newFolder("stop-all-foreign-root")
        val javaBin = File(System.getProperty("java.home"), "bin/java").path
        val classpath = System.getProperty("java.class.path")

        fun runDaemonStopAll(root: File): String {
            val process = ProcessBuilder(
                javaBin,
                "-cp",
                classpath,
                "com.sickworm.intellij.jugg.cmdline.standalone.JuggDaemonKt",
                "--stop-all",
            ).redirectErrorStream(true).apply {
                environment()["JUGG_ROOT_DIR"] = root.absolutePath
                environment().remove("JUGG_PROCESS_LEASE_DIR")
            }.start()
            assertTrue(process.waitFor(20, TimeUnit.SECONDS), "JuggDaemonKt --stop-all timed out")
            val output = process.inputStream.bufferedReader().readText().trim()
            assertEquals(0, process.exitValue(), output)
            return output
        }

        // Empty isolated root reports no running standalone runtime.
        assertEquals("No Jugg standalone Runtime is running.", runDaemonStopAll(isolatedRoot))

        // Start one lease-backed standalone daemon in isolatedRoot and one in foreignRoot.
        fun startLeaseDaemon(root: File): Process {
            val process = ProcessBuilder(
                javaBin,
                "-cp",
                classpath,
                StandaloneRuntimeInstallerTest::class.java.name,
                "lease",
                "standalone",
                root.absolutePath,
            ).redirectErrorStream(true).apply {
                environment()["JUGG_ROOT_DIR"] = root.absolutePath
                environment().remove("JUGG_PROCESS_LEASE_DIR")
            }.start()
            assertEquals("ready", process.inputStream.bufferedReader().readLine())
            return process
        }

        val targetDaemon = startLeaseDaemon(isolatedRoot)
        val foreignDaemon = startLeaseDaemon(foreignRoot)
        try {
            val stopOutput = runDaemonStopAll(isolatedRoot)
            assertTrue(
                stopOutput.contains("Stopped all Jugg standalone Runtimes") && stopOutput.contains(targetDaemon.pid().toString()),
                "Expected stopped PID ${targetDaemon.pid()} in output, got: $stopOutput",
            )
            assertTrue(targetDaemon.waitFor(5, TimeUnit.SECONDS), "Isolated daemon should be stopped by --stop-all")
            assertFalse(foreignDaemon.waitFor(200, TimeUnit.MILLISECONDS), "Foreign-root daemon must stay alive")
        } finally {
            targetDaemon.destroyForcibly()
            foreignDaemon.destroyForcibly()
            targetDaemon.waitFor(5, TimeUnit.SECONDS)
            foreignDaemon.waitFor(5, TimeUnit.SECONDS)
        }
    }

    @Test
    fun `isolated JuggDaemonKt without root property is spared by configured root stop and stopped by isolated root`() {
        val isolatedHome = temporaryFolder.newFolder("user-home")
        val isolatedRoot = temporaryFolder.newFolder("isolated-root")
        val freePort = ServerSocket(0, 0, InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))).use { it.localPort }
        val javaBin = File(System.getProperty("java.home"), "bin/java").path
        val classpath = System.getProperty("java.class.path")

        // Launch a real JuggDaemonKt with JUGG_ROOT_DIR env override and NO -Djugg.root.dir= JVM argument.
        val isolatedDaemon = ProcessBuilder(
            javaBin,
            "-Duser.home=${isolatedHome.absolutePath}",
            "-cp",
            classpath,
            "com.sickworm.intellij.jugg.cmdline.standalone.JuggDaemonKt",
        ).redirectErrorStream(true).apply {
            environment()["JUGG_ROOT_DIR"] = isolatedRoot.absolutePath
            environment()["JUGG_MCP_PORT_RANGE"] = freePort.toString()
            environment().remove("JUGG_PROCESS_LEASE_DIR")
        }.start()

        try {
            val startupLines = mutableListOf<String>()
            val reader = isolatedDaemon.inputStream.bufferedReader()
            var started = false
            while (true) {
                val line = reader.readLine() ?: break
                startupLines += line
                if (line.contains("Jugg standalone daemon started on port")) {
                    started = true
                    break
                }
            }
            assertTrue(started, "Isolated JuggDaemonKt failed to start: ${startupLines.joinToString("\n")}")

            // Stopping the default configured root (~/.jugg under isolatedHome) must NOT kill the isolated daemon.
            val defaultStopProcess = ProcessBuilder(
                javaBin,
                "-Duser.home=${isolatedHome.absolutePath}",
                "-cp",
                classpath,
                "com.sickworm.intellij.jugg.cmdline.standalone.JuggDaemonKt",
                "--stop-all",
            ).redirectErrorStream(true).apply {
                environment().remove("JUGG_ROOT_DIR")
                environment().remove("JUGG_PROCESS_LEASE_DIR")
            }.start()
            assertTrue(defaultStopProcess.waitFor(20, TimeUnit.SECONDS), "Configured-root --stop-all timed out")
            val defaultStopOutput = defaultStopProcess.inputStream.bufferedReader().readText().trim()
            assertEquals(0, defaultStopProcess.exitValue(), defaultStopOutput)
            assertEquals("No Jugg standalone Runtime is running.", defaultStopOutput)
            assertFalse(
                isolatedDaemon.waitFor(300, TimeUnit.MILLISECONDS),
                "Isolated JuggDaemonKt running with JUGG_ROOT_DIR must not be stopped by configured root stop",
            )
            assertTrue(isolatedDaemon.isAlive)

            // Stopping the isolated root itself MUST stop the isolated daemon via its process lease.
            val isolatedStopProcess = ProcessBuilder(
                javaBin,
                "-Duser.home=${isolatedHome.absolutePath}",
                "-cp",
                classpath,
                "com.sickworm.intellij.jugg.cmdline.standalone.JuggDaemonKt",
                "--stop-all",
            ).redirectErrorStream(true).apply {
                environment()["JUGG_ROOT_DIR"] = isolatedRoot.absolutePath
                environment().remove("JUGG_PROCESS_LEASE_DIR")
            }.start()
            assertTrue(isolatedStopProcess.waitFor(20, TimeUnit.SECONDS), "Isolated-root --stop-all timed out")
            val isolatedStopOutput = isolatedStopProcess.inputStream.bufferedReader().readText().trim()
            assertEquals(0, isolatedStopProcess.exitValue(), isolatedStopOutput)
            assertTrue(
                isolatedStopOutput.contains("Stopped all Jugg standalone Runtimes") &&
                    isolatedStopOutput.contains(isolatedDaemon.pid().toString()),
                "Expected isolated daemon PID ${isolatedDaemon.pid()} in output, got: $isolatedStopOutput",
            )
            assertTrue(isolatedDaemon.waitFor(5, TimeUnit.SECONDS), "Isolated JuggDaemonKt should be stopped")
        } finally {
            isolatedDaemon.destroyForcibly()
            isolatedDaemon.waitFor(5, TimeUnit.SECONDS)
        }
    }
}
