package com.sickworm.intellij.jugg.ai.skills

import com.google.gson.JsonParser
import com.sickworm.intellij.jugg.project.runtime.FileExecutionLockManager
import com.sickworm.intellij.jugg.project.runtime.JuggGlobalPathManager
import com.sickworm.intellij.jugg.project.runtime.JuggPathManager
import com.sickworm.intellij.jugg.project.runtime.ProjectLockProcessMain
import com.sickworm.intellij.jugg.project.runtime.RuntimeIdentity
import com.sun.net.httpserver.HttpServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.Mockito.`when`
import org.mockito.Mockito.mock
import java.io.File
import java.io.RandomAccessFile
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.Optional
import java.util.concurrent.TimeUnit

class JuggCliAutoUpdaterIdleStandaloneTest {

    @Test
    fun isStandalonePort_distinguishesStandaloneFromIdea() {
        withMcpServer { tool, _ ->
            when (tool) {
                "version" -> """{"status":"OK","data":{"runtimeType":"standalone"}}"""
                else -> """{"status":"ERROR"}"""
            }
        }.use { server ->
            assertTrue(JuggCliAutoUpdater.isStandalonePort(server.port))
        }

        withMcpServer { tool, _ ->
            when (tool) {
                "version" -> """{"status":"OK","data":{"runtimeType":"idea"}}"""
                else -> """{"status":"ERROR"}"""
            }
        }.use { server ->
            assertFalse(JuggCliAutoUpdater.isStandalonePort(server.port))
        }
    }

    @Test
    fun isStandalonePortIdle_returnsTrueWhenAllProjectsNotCompilingAndUnlocked() {
        val projectDir = Files.createTempDirectory("jugg-idle-proj").toFile()
        withMcpServer { tool, _ ->
            when (tool) {
                "list-projects" -> """{"status":"OK","data":{"projects":[{"projectDir":"${escapeJson(projectDir.absolutePath)}"}]}}"""
                "status" -> """{"status":"OK","data":{"isCompiling":false}}"""
                else -> """{"status":"ERROR"}"""
            }
        }.use { server ->
            assertTrue(JuggCliAutoUpdater.isStandalonePortIdle(server.port))
        }
    }

    @Test
    fun isStandalonePortIdle_returnsFalseWhenProjectIsCompiling() {
        val projectDir = Files.createTempDirectory("jugg-compiling-proj").toFile()
        withMcpServer { tool, _ ->
            when (tool) {
                "list-projects" -> """{"status":"OK","data":{"projects":[{"projectDir":"${escapeJson(projectDir.absolutePath)}"}]}}"""
                "status" -> """{"status":"OK","data":{"isCompiling":true}}"""
                else -> """{"status":"ERROR"}"""
            }
        }.use { server ->
            assertFalse(JuggCliAutoUpdater.isStandalonePortIdle(server.port))
        }
    }

    @Test
    fun isStandalonePortIdle_returnsFalseWhenProjectLockIsHeld() {
        val projectDir = Files.createTempDirectory("jugg-locked-proj").toFile()
        val lockFile = File(projectDir, "build/jugg/runtime.lock").apply {
            parentFile.mkdirs()
            createNewFile()
        }
        RandomAccessFile(lockFile, "rw").channel.use { channel ->
            val lock = channel.lock()
            try {
                withMcpServer { tool, _ ->
                    when (tool) {
                        "list-projects" -> """{"status":"OK","data":{"projects":[{"projectDir":"${escapeJson(projectDir.absolutePath)}"}]}}"""
                        "status" -> """{"status":"OK","data":{"isCompiling":false}}"""
                        else -> """{"status":"ERROR"}"""
                    }
                }.use { server ->
                    assertFalse(JuggCliAutoUpdater.isStandalonePortIdle(server.port))
                }
            } finally {
                lock.release()
            }
        }
    }

    @Test
    fun isProjectLockHeld_doesNotReleaseCurrentProcessKernelLock() {
        val projectDir = Files.createTempDirectory("jugg-cli-updater-lock-probe").toFile()
        val pathManager = JuggPathManager(projectDir)
        val lockManager = FileExecutionLockManager(pathManager, RuntimeIdentity("idea", "test"))
        val childReady = File(projectDir, "child.ready")
        var child: Process? = null
        try {
            lockManager.withProjectLock("idea-compile") {
                assertTrue(JuggCliAutoUpdater.isProjectLockHeld(projectDir))
                child = ProcessBuilder(
                    File(System.getProperty("java.home"), "bin/java").absolutePath,
                    "-Djugg.root.dir=${JuggGlobalPathManager.rootDir}",
                    "-cp",
                    System.getProperty("java.class.path"),
                    ProjectLockProcessMain::class.java.name,
                    projectDir.absolutePath,
                    childReady.absolutePath,
                    "0",
                ).redirectErrorStream(true).start()
                Thread.sleep(500)
                assertFalse("Child process acquired lock after isProjectLockHeld probe", childReady.exists())
                assertTrue("Child process should stay blocked while parent holds project lock", child!!.isAlive)
            }
            var waited = false
            repeat(100) {
                if (childReady.exists()) {
                    waited = true
                    return@repeat
                }
                Thread.sleep(50)
            }
            assertTrue(waited)
            assertTrue(child!!.waitFor(5, TimeUnit.SECONDS))
            assertEquals(0, child!!.exitValue())
            assertFalse(JuggCliAutoUpdater.isProjectLockHeld(projectDir))
        } finally {
            child?.destroyForcibly()
            child?.waitFor(5, TimeUnit.SECONDS)
            projectDir.deleteRecursively()
        }
    }

    @Test
    fun isStandaloneDaemon_matchesBootstrapAndCanonicalRoot() {
        val rootDir = Files.createTempDirectory("jugg-root").toFile()
        val otherRoot = Files.createTempDirectory("jugg-other").toFile()

        val matching = mockProcessHandle(
            arrayOf(
                "-Djugg.root.dir=\"${rootDir.absolutePath}\"",
                "com.sickworm.intellij.jugg.bootstrap.StandaloneBootstrap",
                "--project-dir",
                "/tmp/proj",
            )
        )
        val wrongRoot = mockProcessHandle(
            arrayOf(
                "-Djugg.root.dir=${otherRoot.absolutePath}",
                "com.sickworm.intellij.jugg.bootstrap.StandaloneBootstrap",
            )
        )
        val nonStandalone = mockProcessHandle(arrayOf("com.example.OtherMain"))

        assertTrue(JuggCliAutoUpdater.isStandaloneDaemon(matching, rootDir.canonicalFile))
        assertFalse(JuggCliAutoUpdater.isStandaloneDaemon(wrongRoot, rootDir.canonicalFile))
        assertFalse(JuggCliAutoUpdater.isStandaloneDaemon(nonStandalone, rootDir.canonicalFile))
    }

    private fun mockProcessHandle(args: Array<String>): ProcessHandle {
        val handle = mock(ProcessHandle::class.java)
        val info = mock(ProcessHandle.Info::class.java)
        `when`(handle.info()).thenReturn(info)
        `when`(info.arguments()).thenReturn(Optional.of(args))
        return handle
    }

    private fun escapeJson(value: String): String = value.replace("\\", "\\\\")

    private class TestMcpServer(private val server: HttpServer) : AutoCloseable {
        val port: Int get() = server.address.port
        override fun close() = server.stop(0)
    }

    private fun withMcpServer(handler: (toolName: String, argsJson: String) -> String): TestMcpServer {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/jugg-mcp") { exchange ->
            val requestBody = exchange.requestBody.bufferedReader(Charsets.UTF_8).use { it.readText() }
            val params = JsonParser.parseString(requestBody).asJsonObject.getAsJsonObject("params")
            val toolName = params.get("name").asString
            val argsJson = params.get("arguments")?.toString() ?: "{}"
            val structured = handler(toolName, argsJson)
            val response = """{"jsonrpc":"2.0","id":1,"result":{"structuredContent":$structured}}"""
            val bytes = response.toByteArray(Charsets.UTF_8)
            exchange.sendResponseHeaders(200, bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        server.start()
        return TestMcpServer(server)
    }
}
