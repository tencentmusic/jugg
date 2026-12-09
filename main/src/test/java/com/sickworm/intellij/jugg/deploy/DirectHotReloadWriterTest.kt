package com.sickworm.intellij.jugg.deploy

import com.intellij.openapi.diagnostic.Logger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.Mockito
import org.mockito.kotlin.any
import org.mockito.kotlin.eq
import org.mockito.kotlin.whenever
import java.io.File
import java.util.zip.ZipFile

class DirectHotReloadWriterTest {

    @Test
    fun `writer should create descriptor to dex request before staging`() {
        val adb = RecordingDirectAdb()
        val logger = Mockito.mock(Logger::class.java)
        val sandbox = AppSandboxExecutor(adb, "com.example.app", logger)
        val result = DirectHotReloadWriter(adb, logger, sandbox).apply(
            packageName = "com.example.app",
            pid = 123,
            newClasses = emptyList(),
            modifiedClasses = listOf(
                DirectHotReloadClass("Lcom/example/Foo;", "dex\n035\u0000".toByteArray()),
            ),
            refreshResources = true,
            restartActivity = true,
        )

        assertFalse(result.success)
        assertEquals(listOf("request.txt", "dex/modified/0.dex"), adb.zipEntries)
        assertEquals(
            "JUGG_HOT_RELOAD_V4\nREFRESH_RESOURCES\t1\nRESTART_ACTIVITY\t1\n" +
                "MODIFIED\tLcom/example/Foo;\tdex/modified/0.dex\n",
            adb.requestText,
        )
        assertTrue(adb.scripts.any { it.contains("code_cache/jugg_hot_reload/") })
    }

    @Test
    fun `writer should preserve code only Hot Reload semantics`() {
        val adb = RecordingDirectAdb()
        val logger = Mockito.mock(Logger::class.java)
        val sandbox = AppSandboxExecutor(adb, "com.example.app", logger)

        DirectHotReloadWriter(adb, logger, sandbox).apply(
            packageName = "com.example.app",
            pid = 123,
            newClasses = emptyList(),
            modifiedClasses = listOf(
                DirectHotReloadClass("Lcom/example/Foo;", "dex\n035\u0000".toByteArray()),
            ),
            refreshResources = false,
            restartActivity = false,
        )

        assertTrue(adb.requestText.startsWith(
            "JUGG_HOT_RELOAD_V4\nREFRESH_RESOURCES\t0\nRESTART_ACTIVITY\t0\n",
        ))
    }

    @Test
    fun `writer should allow resource-only runtime apply`() {
        val adb = RecordingDirectAdb()
        val logger = Mockito.mock(Logger::class.java)
        val sandbox = AppSandboxExecutor(adb, "com.example.app", logger)

        DirectHotReloadWriter(adb, logger, sandbox).apply(
            packageName = "com.example.app",
            pid = 123,
            newClasses = emptyList(),
            modifiedClasses = emptyList(),
            refreshResources = true,
            restartActivity = true,
        )

        assertEquals(listOf("request.txt"), adb.zipEntries)
        assertEquals(
            "JUGG_HOT_RELOAD_V4\nREFRESH_RESOURCES\t1\nRESTART_ACTIVITY\t1\n",
            adb.requestText,
        )
    }

    @Test
    fun `writer should send new classes separately from modified classes`() {
        val adb = RecordingDirectAdb()
        val logger = Mockito.mock(Logger::class.java)
        val sandbox = AppSandboxExecutor(adb, "com.example.app", logger)

        DirectHotReloadWriter(adb, logger, sandbox).apply(
            packageName = "com.example.app",
            pid = 123,
            newClasses = listOf(
                DirectHotReloadClass("com.example.NewClass", "dex\n035\u0000".toByteArray()),
            ),
            modifiedClasses = listOf(
                DirectHotReloadClass("Lcom/example/Foo;", "dex\n035\u0000".toByteArray()),
            ),
            refreshResources = false,
            restartActivity = true,
        )

        assertEquals(
            listOf("request.txt", "dex/new/0.dex", "dex/modified/0.dex"),
            adb.zipEntries,
        )
        assertEquals(
            "JUGG_HOT_RELOAD_V4\nREFRESH_RESOURCES\t0\nRESTART_ACTIVITY\t1\n" +
                "NEW\tcom.example.NewClass\tdex/new/0.dex\n" +
                "MODIFIED\tLcom/example/Foo;\tdex/modified/0.dex\n",
            adb.requestText,
        )
    }

    @Test
    fun `writer should allow empty Apply Changes request`() {
        val adb = RecordingDirectAdb()
        val logger = Mockito.mock(Logger::class.java)
        val sandbox = AppSandboxExecutor(adb, "com.example.app", logger)

        DirectHotReloadWriter(adb, logger, sandbox).apply(
            packageName = "com.example.app",
            pid = 123,
            newClasses = emptyList(),
            modifiedClasses = emptyList(),
            refreshResources = false,
            restartActivity = false,
        )

        assertEquals(listOf("request.txt"), adb.zipEntries)
        assertEquals(
            "JUGG_HOT_RELOAD_V4\nREFRESH_RESOURCES\t0\nRESTART_ACTIVITY\t0\n",
            adb.requestText,
        )
    }

    @Test
    fun `apply completes full V4 lifecycle and cleans request directory and remote zip on OK`() {
        val adb = FullLifecycleDirectAdb(
            pollResponses = listOf("", "OK\t1\t0"),
        )
        val logger = Mockito.mock(Logger::class.java)
        val sandbox = AppSandboxExecutor(adb, "com.example.app", logger)
        var capturedRequestDir: String? = null
        var attachedArgs: Triple<Int, String, String>? = null

        val result = Mockito.mockConstruction(JuggJvmtiAgentManager::class.java) { manager, _ ->
            whenever(
                manager.prepareHotReloadAgent(
                    eq("com.example.app"),
                    any(),
                    eq(sandbox),
                ),
            ).thenAnswer { invocation ->
                capturedRequestDir = invocation.getArgument(1)
                "/data/user/0/com.example.app/code_cache/libjugg_agent.so"
            }
            whenever(
                manager.attachHotReloadAgent(
                    eq(456),
                    eq("/data/user/0/com.example.app/code_cache/libjugg_agent.so"),
                    any(),
                ),
            ).thenAnswer { invocation ->
                attachedArgs = Triple(
                    invocation.getArgument(0),
                    invocation.getArgument(1),
                    invocation.getArgument(2),
                )
                true
            }
        }.use {
            DirectHotReloadWriter(adb, logger, sandbox).apply(
                packageName = "com.example.app",
                pid = 456,
                newClasses = emptyList(),
                modifiedClasses = listOf(
                    DirectHotReloadClass("Lcom/example/Foo;", "dex\n035\u0000".toByteArray()),
                ),
                refreshResources = false,
                restartActivity = false,
            )
        }

        assertTrue(result.success)
        assertEquals("OK\t1\t0", result.detail)
        val requestDir = requireNotNull(capturedRequestDir)
        assertEquals("/data/user/0/com.example.app/$requestDir", attachedArgs?.third)
        assertTrue(adb.scripts.any { it.contains("rm -rf $requestDir") })
        assertTrue(adb.shellCmds.any { it.startsWith("rm -f /data/local/tmp/jugg/hot-reload/") })
    }

    @Test
    fun `apply parses all error statuses and still cleans request directory`() {
        val errorStatuses = listOf(
            "ERROR\tdefine_new_classes\t0\tboom",
            "CLASS_NOT_FOUND\tLcom/example/Foo;",
            "MISSING\tLcom/example/Bar;",
            "UNMODIFIABLE\tLjava/lang/String;",
        )
        errorStatuses.forEach { statusLine ->
            val adb = FullLifecycleDirectAdb(pollResponses = listOf(statusLine))
            val logger = Mockito.mock(Logger::class.java)
            val sandbox = AppSandboxExecutor(adb, "com.example.app", logger)
            var capturedRequestDir: String? = null

            val result = Mockito.mockConstruction(JuggJvmtiAgentManager::class.java) { manager, _ ->
                whenever(
                    manager.prepareHotReloadAgent(any(), any(), eq(sandbox)),
                ).thenAnswer { invocation ->
                    capturedRequestDir = invocation.getArgument(1)
                    "/data/user/0/com.example.app/code_cache/libjugg_agent.so"
                }
                whenever(
                    manager.attachHotReloadAgent(any(), any(), any()),
                ).thenReturn(true)
            }.use {
                DirectHotReloadWriter(adb, logger, sandbox).apply(
                    packageName = "com.example.app",
                    pid = 123,
                    newClasses = emptyList(),
                    modifiedClasses = listOf(
                        DirectHotReloadClass("Lcom/example/Foo;", "dex\n035\u0000".toByteArray()),
                    ),
                    refreshResources = false,
                    restartActivity = false,
                )
            }

            assertFalse(statusLine, result.success)
            assertEquals(statusLine, result.detail)
            val requestDir = requireNotNull(capturedRequestDir)
            assertTrue("Expected cleanup of $requestDir for $statusLine", adb.scripts.any { it.contains("rm -rf $requestDir") })
        }
    }

    @Test
    fun `apply rejects invalid class count, non-direct sandbox modes, and malformed inputs`() {
        val logger = Mockito.mock(Logger::class.java)
        val directAdb = FullLifecycleDirectAdb()
        val directSandbox = AppSandboxExecutor(directAdb, "com.example.app", logger)

        val tooManyClasses = (0..512).map { index ->
            DirectHotReloadClass("com.example.C$index", byteArrayOf(1))
        }
        val countResult = DirectHotReloadWriter(directAdb, logger, directSandbox).apply(
            "com.example.app", 1, tooManyClasses, emptyList(), false, false,
        )
        assertFalse(countResult.success)
        assertTrue(countResult.detail.contains("invalid class count"))

        val runAsAdb = object : FullLifecycleDirectAdb() {
            override fun execAdbShellScript(cmd: String): String {
                return if (cmd.contains("__JUGG_RUN_AS_OK__")) {
                    "__JUGG_RUN_AS_OK__:10001\n__JUGG_RUN_AS_CONTEXT__:ctx|ctx"
                } else {
                    ""
                }
            }
        }
        val runAsSandbox = AppSandboxExecutor(runAsAdb, "com.example.app", logger)
        assertEquals(AppSandboxExecutor.Mode.RUN_AS, runAsSandbox.mode)
        val modeResult = DirectHotReloadWriter(runAsAdb, logger, runAsSandbox).apply(
            "com.example.app", 1, emptyList(), emptyList(), false, false,
        )
        assertFalse(modeResult.success)
        assertEquals("direct app sandbox unavailable", modeResult.detail)

        val writer = DirectHotReloadWriter(directAdb, logger, directSandbox)
        try {
            writer.apply("com.example.app", 1, emptyList(), listOf(DirectHotReloadClass("com.example.NotDescriptor", byteArrayOf(1))), false, false)
            org.junit.Assert.fail("Expected IllegalArgumentException for invalid descriptor")
        } catch (expected: IllegalArgumentException) {
            assertTrue(expected.message!!.contains("Invalid class descriptor"))
        }
        try {
            writer.apply("com.example.app", 1, listOf(DirectHotReloadClass("com.example.Tab\tName", byteArrayOf(1))), emptyList(), false, false)
            org.junit.Assert.fail("Expected IllegalArgumentException for tab in new class name")
        } catch (expected: IllegalArgumentException) {
            assertTrue(expected.message!!.contains("Invalid class name"))
        }
        try {
            writer.apply("com.example.app", 1, listOf(DirectHotReloadClass("com.example.Empty", ByteArray(0))), emptyList(), false, false)
            org.junit.Assert.fail("Expected IllegalArgumentException for empty dex")
        } catch (expected: IllegalArgumentException) {
            assertTrue(expected.message!!.contains("Invalid dex size"))
        }
    }

    @Test
    fun `apply returns explicit failure details when push, agent prep, or attach fails`() {
        val logger = Mockito.mock(Logger::class.java)

        val pushFailAdb = FullLifecycleDirectAdb(pushOk = false)
        val pushFailResult = DirectHotReloadWriter(
            pushFailAdb, logger, AppSandboxExecutor(pushFailAdb, "com.example.app", logger),
        ).apply("com.example.app", 1, emptyList(), emptyList(), false, false)
        assertFalse(pushFailResult.success)
        assertEquals("request push failed", pushFailResult.detail)

        val prepFailAdb = FullLifecycleDirectAdb()
        val prepFailSandbox = AppSandboxExecutor(prepFailAdb, "com.example.app", logger)
        val prepFailResult = Mockito.mockConstruction(JuggJvmtiAgentManager::class.java) { manager, _ ->
            whenever(manager.prepareHotReloadAgent(any(), any(), eq(prepFailSandbox)))
                .thenReturn(null)
        }.use {
            DirectHotReloadWriter(prepFailAdb, logger, prepFailSandbox)
                .apply("com.example.app", 1, emptyList(), emptyList(), false, false)
        }
        assertFalse(prepFailResult.success)
        assertEquals("dynamic agent preparation failed", prepFailResult.detail)

        val attachFailAdb = FullLifecycleDirectAdb()
        val attachFailSandbox = AppSandboxExecutor(attachFailAdb, "com.example.app", logger)
        val attachFailResult = Mockito.mockConstruction(JuggJvmtiAgentManager::class.java) { manager, _ ->
            whenever(manager.prepareHotReloadAgent(any(), any(), eq(attachFailSandbox)))
                .thenReturn("/agent.so")
            whenever(manager.attachHotReloadAgent(any(), any(), any()))
                .thenReturn(false)
        }.use {
            DirectHotReloadWriter(attachFailAdb, logger, attachFailSandbox)
                .apply("com.example.app", 1, emptyList(), emptyList(), false, false)
        }
        assertFalse(attachFailResult.success)
        assertEquals("attach-agent failed", attachFailResult.detail)
    }

    @Test
    fun `apply preserves request directory on timeout and rethrows InterruptedException with interrupt flag`() {
        val logger = Mockito.mock(Logger::class.java)
        val interruptAdb = FullLifecycleDirectAdb(pollResponses = listOf(""))
        val interruptSandbox = AppSandboxExecutor(interruptAdb, "com.example.app", logger)

        Thread.currentThread().interrupt()
        try {
            Mockito.mockConstruction(JuggJvmtiAgentManager::class.java) { manager, _ ->
                whenever(manager.prepareHotReloadAgent(any(), any(), eq(interruptSandbox)))
                    .thenReturn("/agent.so")
                whenever(manager.attachHotReloadAgent(any(), any(), any()))
                    .thenReturn(true)
            }.use {
                try {
                    DirectHotReloadWriter(interruptAdb, logger, interruptSandbox)
                        .apply("com.example.app", 1, emptyList(), emptyList(), false, false)
                    org.junit.Assert.fail("Expected InterruptedException")
                } catch (expected: InterruptedException) {
                    assertTrue(Thread.currentThread().isInterrupted)
                }
            }
        } finally {
            Thread.interrupted()
        }
        assertFalse(interruptAdb.scripts.any { it.contains("rm -rf code_cache/jugg_hot_reload/") })
        assertTrue(interruptAdb.shellCmds.any { it.startsWith("rm -f /data/local/tmp/jugg/hot-reload/") })
    }

    private open class FullLifecycleDirectAdb(
        private val pollResponses: List<String> = emptyList(),
        private val pushOk: Boolean = true,
    ) : IDeviceAdb {
        val scripts = mutableListOf<String>()
        val shellCmds = mutableListOf<String>()
        private var pollIndex = 0
        override val displayName: String = "fake"
        override val api: Int = 35
        override val serial: String = "serial"
        override val isOnline: Boolean = true

        override fun execAdbShellCmd(cmd: String): String {
            shellCmds += cmd
            return when {
                cmd.startsWith("dumpsys package ") -> "dataDir=/data/user/0/com.example.app"
                else -> ""
            }
        }

        override fun execAdbShellScript(cmd: String): String {
            scripts += cmd
            return when {
                cmd.contains("__JUGG_RUN_AS_OK__") ->
                    "__JUGG_RUN_AS_OK__:1000\n__JUGG_RUN_AS_CONTEXT__:ctx|ctx"
                cmd.contains("__JUGG_DIRECT_SANDBOX_OK__") -> "__JUGG_DIRECT_SANDBOX_OK__"
                cmd.contains("__JUGG_HOT_RELOAD__ STAGED") ->
                    "__JUGG_HOT_RELOAD__ STAGED\n__JUGG_APP_SANDBOX_REPAIR_START__\n__JUGG_APP_SANDBOX_REPAIRED__"
                cmd.contains("result.txt") -> {
                    val response = pollResponses.getOrElse(pollIndex) { "" }
                    pollIndex++
                    response
                }
                else -> ""
            }
        }

        override fun push(from: File, to: String): Boolean = pushOk
        override fun pull(from: String, to: File): Boolean = true
        override fun getDefaultLaunchActivity(apkFile: File): String? = null
        override fun getArch(packageName: String): String = "ARCH_64_BIT"
        override fun getProperty(name: String): String? = null
    }

    private class RecordingDirectAdb : IDeviceAdb {
        var zipEntries = emptyList<String>()
        var requestText = ""
        val scripts = mutableListOf<String>()
        override val displayName: String = "fake"
        override val api: Int = 35
        override val serial: String = "serial"
        override val isOnline: Boolean = true

        override fun execAdbShellCmd(cmd: String): String {
            return when {
                cmd.startsWith("dumpsys package ") -> "dataDir=/data/user/0/com.example.app"
                else -> ""
            }
        }

        override fun execAdbShellScript(cmd: String): String {
            scripts += cmd
            return when {
                cmd.contains("__JUGG_RUN_AS_OK__") ->
                    "__JUGG_RUN_AS_OK__:1000\n__JUGG_RUN_AS_CONTEXT__:ctx|ctx"
                cmd.contains("__JUGG_DIRECT_SANDBOX_OK__") -> "__JUGG_DIRECT_SANDBOX_OK__"
                else -> "staging failed\n__JUGG_APP_SANDBOX_REPAIR_START__\n" +
                    "__JUGG_APP_SANDBOX_REPAIRED__"
            }
        }

        override fun push(from: File, to: String): Boolean {
            ZipFile(from).use { zip ->
                zipEntries = zip.entries().asSequence().map { it.name }.toList()
                requestText = zip.getInputStream(zip.getEntry("request.txt")).bufferedReader().readText()
            }
            return true
        }

        override fun pull(from: String, to: File): Boolean = true
        override fun getDefaultLaunchActivity(apkFile: File): String? = null
        override fun getArch(packageName: String): String = "ARCH_64_BIT"
        override fun getProperty(name: String): String? = null
    }
}
