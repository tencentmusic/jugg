package com.sickworm.intellij.jugg.project.runtime

import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import javax.tools.ToolProvider
import kotlin.test.*

class JuggProcessLeaseTest {
    @get:org.junit.Rule val isolatedHome = com.sickworm.intellij.jugg.mock.IsolatedHomeRule()
    @Test fun liveProcessLocksSurviveIdleAndReleaseOnProcessExit() {
        val home = Files.createTempDirectory("jugg-lease-中文").toFile()
        val root = File(home, "root")
        val classpath = System.getProperty("java.class.path")
        val process = ProcessBuilder(File(System.getProperty("java.home"), "bin/java").path,
            "-Duser.home=${JuggGlobalPathManager.currentUserHome}", "-cp", classpath, JuggProcessLeaseTest::class.java.name, root.path).redirectErrorStream(true).start()
        try {
            assertEquals("ready", process.inputStream.bufferedReader().readLine())
            assertEquals(setOf(process.pid()), JuggProcessLease.liveProcesses("idea", root))
            JuggProcessLease.acquire("idea", root).use {
                assertEquals(2, JuggProcessLease.liveProcesses("idea", root).size)
                assertFailsWith<IllegalStateException> {
                    JuggGlobalDirectoryMigration(root, home).prepare(home.resolve("new"))
                }
                assertFalse(home.resolve(".juggdir").exists())
            }
            assertTrue(JuggProcessLease.liveProcesses("standalone", root).isEmpty())
            process.destroyForcibly()
            assertTrue(process.waitFor(5, TimeUnit.SECONDS))
            assertTrue(JuggProcessLease.liveProcesses("idea", root).isEmpty())
        } finally {
            process.destroyForcibly()
            process.waitFor(5, TimeUnit.SECONDS)
            home.deleteRecursively()
        }
    }

    @Test fun stopStandaloneProcessesStopsLeaseBackedDaemonWithoutBootstrapArguments() {
        val temp = Files.createTempDirectory("jugg-lease-stop").toFile()
        val targetRoot = File(temp, "custom-root").apply { mkdirs() }
        val foreignRoot = File(temp, "foreign-root").apply { mkdirs() }
        val targetStandalone = startLeaseHolder("standalone", targetRoot)
        val foreignStandalone = startLeaseHolder("standalone", foreignRoot)
        val targetIdea = startLeaseHolder("idea", targetRoot)
        try {
            assertEquals(setOf(targetStandalone.pid()), JuggProcessLease.liveProcesses("standalone", targetRoot))
            JuggProcessLease.acquire("idea", targetRoot).use {
                JuggProcessLease.stopStandaloneProcesses(targetRoot)
                assertTrue(targetStandalone.waitFor(5, TimeUnit.SECONDS), "Lease-backed standalone daemon should be stopped")
                assertFalse(foreignStandalone.waitFor(200, TimeUnit.MILLISECONDS), "Foreign-root standalone daemon must remain alive")
                assertFalse(targetIdea.waitFor(200, TimeUnit.MILLISECONDS), "IDEA process lease must remain alive")
                assertTrue(JuggProcessLease.liveProcesses("standalone", targetRoot).isEmpty())
                assertEquals(setOf(foreignStandalone.pid()), JuggProcessLease.liveProcesses("standalone", foreignRoot))
                assertEquals(setOf(targetIdea.pid(), ProcessHandle.current().pid()), JuggProcessLease.liveProcesses("idea", targetRoot))
            }
        } finally {
            listOf(targetStandalone, foreignStandalone, targetIdea).forEach {
                it.destroyForcibly()
                it.waitFor(5, TimeUnit.SECONDS)
            }
            temp.deleteRecursively()
        }
    }

    @Test fun stopStandaloneProcessesMatchesConfiguredCustomRootAndSparesControlInvocations() {
        val temp = Files.createTempDirectory("jugg-lease-custom-root").toFile()
        val customRoot = File(temp, "configured-root").apply { mkdirs() }
        JuggGlobalPathManager.writeRootLocation(customRoot)
        val classes = compileFakeStandaloneBootstrap(temp)
        val daemon = startFakeBootstrapWithoutRootProp(classes, temp.resolve("daemon.ready"), emptyList())
        val verifyControl = startFakeBootstrapWithoutRootProp(classes, temp.resolve("verify.ready"), listOf("--verify"))
        try {
            JuggProcessLease.stopStandaloneProcesses(customRoot)
            assertTrue(daemon.waitFor(5, TimeUnit.SECONDS), "Custom-root standalone daemon without -Djugg.root.dir should be stopped")
            assertFalse(verifyControl.waitFor(200, TimeUnit.MILLISECONDS), "Control --verify invocation must remain alive")
        } finally {
            daemon.destroyForcibly()
            verifyControl.destroyForcibly()
            daemon.waitFor(5, TimeUnit.SECONDS)
            verifyControl.waitFor(5, TimeUnit.SECONDS)
            temp.deleteRecursively()
        }
    }

    private fun startLeaseHolder(type: String, root: File): Process {
        val classpath = System.getProperty("java.class.path")
        val process = ProcessBuilder(
            File(System.getProperty("java.home"), "bin/java").path,
            "-Duser.home=${JuggGlobalPathManager.currentUserHome}",
            "-cp",
            classpath,
            JuggProcessLeaseTest::class.java.name,
            root.path,
            type,
        ).redirectErrorStream(true).start()
        assertEquals("ready", process.inputStream.bufferedReader().readLine())
        return process
    }

    private fun compileFakeStandaloneBootstrap(temp: File): File {
        val source = temp.resolve("src/com/sickworm/intellij/jugg/bootstrap/StandaloneBootstrap.java")
        val classes = temp.resolve("classes").apply { mkdirs() }
        source.parentFile.mkdirs()
        source.writeText("""
            package com.sickworm.intellij.jugg.bootstrap;
            public final class StandaloneBootstrap {
                public static void main(String[] args) throws Exception {
                    java.nio.file.Files.writeString(java.nio.file.Path.of(System.getProperty("fake.ready")), "ready");
                    Thread.sleep(Long.MAX_VALUE);
                }
            }
        """.trimIndent())
        val compiler = checkNotNull(ToolProvider.getSystemJavaCompiler())
        assertEquals(0, compiler.run(null, null, null, "-d", classes.path, source.path))
        return classes
    }

    private fun startFakeBootstrapWithoutRootProp(classes: File, readyFile: File, args: List<String>): Process {
        val java = File(System.getProperty("java.home"), "bin/java")
        val command = listOf(
            java.path,
            "-Dfake.ready=${readyFile.path}",
            "-cp",
            classes.path,
            "com.sickworm.intellij.jugg.bootstrap.StandaloneBootstrap",
        ) + args
        val process = ProcessBuilder(command).start()
        repeat(100) {
            if (readyFile.isFile) return process
            Thread.sleep(20)
        }
        process.destroyForcibly()
        error("Fake standalone bootstrap did not start")
    }

    companion object {
        @JvmStatic fun main(args: Array<String>) {
            val type = args.getOrElse(1) { "idea" }
            JuggProcessLease.acquire(type, File(args[0])).use {
                println("ready")
                System.`in`.read()
            }
        }
    }
}
