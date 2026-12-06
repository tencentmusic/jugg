package com.sickworm.intellij.jugg.project.runtime

import org.junit.Test
import java.io.File
import java.nio.channels.FileChannel
import java.nio.channels.OverlappingFileLockException
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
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

    @Test fun stopStandaloneProcessesSparesJuggDaemonWithoutRootPropertyForConfiguredRoot() {
        val temp = Files.createTempDirectory("jugg-lease-daemon-no-prop").toFile()
        val configuredRoot = File(temp, "configured-root").apply { mkdirs() }
        val isolatedRoot = File(temp, "isolated-root").apply { mkdirs() }
        JuggGlobalPathManager.writeRootLocation(configuredRoot)
        val classes = compileFakeJuggDaemon(temp)
        val envOnlyDaemon = startFakeJuggDaemon(classes, temp.resolve("env-only.ready"), rootProp = null, envRoot = isolatedRoot)
        val explicitPropDaemon = startFakeJuggDaemon(classes, temp.resolve("explicit.ready"), rootProp = isolatedRoot, envRoot = null)
        try {
            val stoppedForConfigured = JuggProcessLease.stopStandaloneProcesses(configuredRoot)
            assertFalse(envOnlyDaemon.pid() in stoppedForConfigured, "JuggDaemonKt without -Djugg.root.dir must not match configuredRootDir")
            assertFalse(envOnlyDaemon.waitFor(200, TimeUnit.MILLISECONDS), "Isolated JuggDaemonKt without -Djugg.root.dir must stay alive")
            assertFalse(explicitPropDaemon.waitFor(200, TimeUnit.MILLISECONDS), "Explicit isolated JuggDaemonKt must stay alive")

            val stoppedForIsolated = JuggProcessLease.stopStandaloneProcesses(isolatedRoot)
            assertTrue(explicitPropDaemon.pid() in stoppedForIsolated)
            assertTrue(explicitPropDaemon.waitFor(5, TimeUnit.SECONDS))
            assertFalse(envOnlyDaemon.waitFor(200, TimeUnit.MILLISECONDS), "Env-only JuggDaemonKt without lease is not killed by fallback scan")
        } finally {
            envOnlyDaemon.destroyForcibly()
            explicitPropDaemon.destroyForcibly()
            envOnlyDaemon.waitFor(5, TimeUnit.SECONDS)
            explicitPropDaemon.waitFor(5, TimeUnit.SECONDS)
            temp.deleteRecursively()
        }
    }

    @Test fun closeIsIdempotentAndRemovesLease() {
        val home = Files.createTempDirectory("jugg-lease-close").toFile()
        val root = File(home, "root")
        try {
            val lease = JuggProcessLease.acquire("idea", root)
            assertEquals(setOf(ProcessHandle.current().pid()), JuggProcessLease.liveProcesses("idea", root))
            lease.close()
            lease.close()
            assertTrue(JuggProcessLease.liveProcesses("idea", root).isEmpty())
        } finally {
            home.deleteRecursively()
        }
    }

    @Test fun liveProcessesDoesNotReleaseCurrentProcessKernelLock() {
        val home = Files.createTempDirectory("jugg-lease-probe").toFile()
        val root = File(home, "root")
        val otherRoot = File(home, "other-root")
        val currentPid = ProcessHandle.current().pid()
        try {
            JuggProcessLease.acquire("idea", root).use {
                assertEquals(setOf(currentPid), JuggProcessLease.liveProcesses("idea", root))
                assertTrue(JuggProcessLease.liveProcesses("idea", otherRoot).isEmpty())

                val probe = ProcessBuilder(
                    File(System.getProperty("java.home"), "bin/java").path,
                    "-Duser.home=${JuggGlobalPathManager.currentUserHome}",
                    "-cp",
                    System.getProperty("java.class.path"),
                    JuggProcessLeaseTest::class.java.name,
                    "probe",
                    "idea",
                    root.path,
                ).redirectErrorStream(true).start()
                try {
                    val output = probe.inputStream.bufferedReader().readText().trim()
                    assertTrue(probe.waitFor(5, TimeUnit.SECONDS))
                    assertEquals(0, probe.exitValue(), "Probe process failed: $output")
                    val observedPids = output.split(',').mapNotNull { it.trim().toLongOrNull() }.toSet()
                    assertEquals(setOf(currentPid), observedPids, "Kernel lease lock was released by in-process probe")
                } finally {
                    probe.destroyForcibly()
                    probe.waitFor(5, TimeUnit.SECONDS)
                }
            }
        } finally {
            home.deleteRecursively()
        }
    }

    @Test fun liveProcessesDoesNotRecreateMissingLockTarget() {
        val home = Files.createTempDirectory("jugg-lease-dangling").toFile()
        val root = File(home, "root")
        val missingTarget = File(home, "deleted-target.lock")
        val leaseDir = JuggGlobalPathManager.processLeaseDir
        assertTrue(leaseDir.isDirectory || leaseDir.mkdirs())
        val danglingLink = File(leaseDir, "dangling-${UUID.randomUUID()}.lock")
        try {
            Files.createSymbolicLink(danglingLink.toPath(), missingTarget.toPath())
            assertTrue(JuggProcessLease.liveProcesses("idea", root).isEmpty())
            assertFalse(missingTarget.exists(), "Probing a vanished lease file must not recreate it")
        } finally {
            Files.deleteIfExists(danglingLink.toPath())
            home.deleteRecursively()
        }
    }

    @Test fun liveProcessesDoesNotReleaseKernelLockDuringConcurrentAcquire() {
        val home = Files.createTempDirectory("jugg-lease-concurrent-acquire").toFile()
        val root = File(home, "root")
        val otherRoot = File(home, "other-root")
        val leaseCount = 40
        val polling = AtomicBoolean(true)
        val pollerError = AtomicReference<Throwable?>()
        val started = CountDownLatch(2)
        val pollers = listOf(root, otherRoot).map { queryRoot ->
            Thread {
                started.countDown()
                try {
                    while (polling.get()) {
                        JuggProcessLease.liveProcesses("idea", queryRoot)
                    }
                } catch (e: Throwable) {
                    pollerError.compareAndSet(null, e)
                }
            }.apply {
                isDaemon = true
                start()
            }
        }
        val leases = mutableListOf<JuggProcessLease>()
        try {
            assertTrue(started.await(5, TimeUnit.SECONDS))
            repeat(leaseCount) {
                leases += JuggProcessLease.acquire("idea", root)
            }
            assertEquals(setOf(ProcessHandle.current().pid()), JuggProcessLease.liveProcesses("idea", root))
            polling.set(false)
            pollers.forEach { it.join(5_000) }
            pollerError.get()?.let { throw AssertionError("Concurrent liveProcesses poller failed", it) }

            val checker = ProcessBuilder(
                File(System.getProperty("java.home"), "bin/java").path,
                "-Duser.home=${JuggGlobalPathManager.currentUserHome}",
                "-cp",
                System.getProperty("java.class.path"),
                JuggProcessLeaseTest::class.java.name,
                "check-locks",
                JuggGlobalPathManager.processLeaseDir.path,
                leaseCount.toString(),
            ).redirectErrorStream(true).start()
            try {
                val output = checker.inputStream.bufferedReader().readText().trim()
                assertTrue(checker.waitFor(10, TimeUnit.SECONDS), "Lock checker process timed out")
                assertEquals(0, checker.exitValue(), "Kernel lease lock was released during concurrent acquire/probe: $output")
            } finally {
                checker.destroyForcibly()
                checker.waitFor(5, TimeUnit.SECONDS)
            }
        } finally {
            polling.set(false)
            pollers.forEach { it.join(5_000) }
            leases.forEach { runCatching { it.close() } }
            home.deleteRecursively()
        }
        assertTrue(JuggProcessLease.liveProcesses("idea", root).isEmpty())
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

    private fun compileFakeJuggDaemon(temp: File): File {
        val source = temp.resolve("daemon-src/com/sickworm/intellij/jugg/cmdline/standalone/JuggDaemonKt.java")
        val classes = temp.resolve("daemon-classes").apply { mkdirs() }
        source.parentFile.mkdirs()
        source.writeText("""
            package com.sickworm.intellij.jugg.cmdline.standalone;
            public final class JuggDaemonKt {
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

    private fun startFakeJuggDaemon(classes: File, readyFile: File, rootProp: File?, envRoot: File?): Process {
        val java = File(System.getProperty("java.home"), "bin/java")
        val command = mutableListOf(
            java.path,
            "-Dfake.ready=${readyFile.path}",
        )
        if (rootProp != null) {
            command += "-Djugg.root.dir=${rootProp.path}"
        }
        command += listOf("-cp", classes.path, "com.sickworm.intellij.jugg.cmdline.standalone.JuggDaemonKt")
        val process = ProcessBuilder(command).apply {
            if (envRoot != null) environment()["JUGG_ROOT_DIR"] = envRoot.path
            else environment().remove("JUGG_ROOT_DIR")
        }.start()
        repeat(100) {
            if (readyFile.isFile) return process
            Thread.sleep(20)
        }
        process.destroyForcibly()
        error("Fake JuggDaemonKt did not start")
    }

    companion object {
        @JvmStatic fun main(args: Array<String>) {
            if (args.size >= 3 && args[0] == "probe") {
                println(JuggProcessLease.liveProcesses(args[1], File(args[2])).sorted().joinToString(","))
                return
            }
            if (args.firstOrNull() == "check-locks") {
                val leaseDir = File(args[1])
                val expectedCount = args[2].toInt()
                val lockFiles = leaseDir.listFiles()?.filter { it.extension == "lock" }.orEmpty()
                if (lockFiles.size != expectedCount) {
                    System.err.println("expected=$expectedCount actual=${lockFiles.size}")
                    kotlin.system.exitProcess(2)
                }
                val unlocked = mutableListOf<String>()
                for (file in lockFiles) {
                    FileChannel.open(file.toPath(), StandardOpenOption.READ, StandardOpenOption.WRITE).use { channel ->
                        val lock = try {
                            channel.tryLock(0, 1, false)
                        } catch (_: OverlappingFileLockException) {
                            null
                        }
                        if (lock != null) {
                            lock.release()
                            unlocked += file.name
                        }
                    }
                }
                if (unlocked.isNotEmpty()) {
                    System.err.println("unlocked=${unlocked.size}/${lockFiles.size}: ${unlocked.take(5)}")
                    kotlin.system.exitProcess(1)
                }
                println("locked=${lockFiles.size}")
                return
            }
            val type = args.getOrElse(1) { "idea" }
            JuggProcessLease.acquire(type, File(args[0])).use {
                println("ready")
                System.`in`.read()
            }
        }
    }
}
