package com.sickworm.intellij.jugg.project.runtime

import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.TimeUnit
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

    companion object {
        @JvmStatic fun main(args: Array<String>) {
            if (args.size >= 3 && args[0] == "probe") {
                println(JuggProcessLease.liveProcesses(args[1], File(args[2])).sorted().joinToString(","))
                return
            }
            JuggProcessLease.acquire("idea", File(args[0])).use {
                println("ready")
                System.`in`.read()
            }
        }
    }
}
