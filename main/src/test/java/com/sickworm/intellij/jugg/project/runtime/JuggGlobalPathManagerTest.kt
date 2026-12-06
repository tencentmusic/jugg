package com.sickworm.intellij.jugg.project.runtime

import com.sickworm.intellij.jugg.mock.IsolatedHomeRule
import org.junit.Rule
import org.junit.Test
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class JuggGlobalPathManagerTest {
    @get:Rule val isolatedHome = IsolatedHomeRule()

    @Test fun `startup selects the configured locator directory`() {
        val home = File(System.getProperty("user.home"))
        val target = File(home, "custom storage")
        File(home, ".juggdir").writeText("juggdir: ${target.absolutePath}\n")
        assertEquals(target, JuggGlobalPathManager.rootDir)
        assertTrue(target.isDirectory)
    }

    @Test fun `startup falls back when the preferred path is blocked`() {
        val home = File(System.getProperty("user.home"))
        File(home, ".jugg").writeText("blocked")
        System.setProperty("java.io.tmpdir", home.path)
        System.setProperty("user.name", "a/b")
        assertEquals(File(home, "jugg-a_b"), JuggGlobalPathManager.rootDir)
        assertTrue(JuggGlobalPathManager.rootDir.isDirectory)
    }

    @Test fun `resolution fails when both directories are blocked`() {
        val home = File(System.getProperty("user.home"))
        // Initialize a valid Runtime before checking another resolution failure.
        JuggGlobalPathManager.rootDir
        File(home, ".jugg").deleteRecursively()
        File(home, ".jugg").writeText("blocked")
        System.setProperty("java.io.tmpdir", home.path)
        System.setProperty("user.name", "blocked")
        File(home, "jugg-blocked").writeText("blocked")
        assertFailsWith<IllegalStateException> { JuggGlobalPathManager.resolveRootDir() }
    }

    @Test fun `default and juggdir migration preserve home process lease dir`() {
        val home = File(System.getProperty("user.home"))
        val target = File(home, "migrated-root")
        File(home, ".juggdir").writeText("juggdir: ${target.absolutePath}\n")

        assertEquals(target, JuggGlobalPathManager.rootDir)
        assertEquals(File(home, ".jugg-instances"), JuggGlobalPathManager.processLeaseDir)
    }

    @Test fun `env root override isolates root and process lease dir with property precedence`() {
        val home = File(System.getProperty("user.home"))
        val juggdirTarget = File(home, "from-juggdir")
        File(home, ".juggdir").writeText("juggdir: ${juggdirTarget.absolutePath}\n")
        val envRoot = File(home, "from-env")
        val propRoot = File(home, "from-prop")
        val envLease = File(home, "env-leases")
        val propLease = File(home, "prop-leases")

        // 1. JUGG_ROOT_DIR overrides ~/.juggdir and isolates processLeaseDir to <rootDir>/instances.
        val (rootFromEnv, leaseFromEnv) = probePathsInSubprocess(
            home = home,
            env = mapOf("JUGG_ROOT_DIR" to envRoot.absolutePath),
        )
        assertEquals(envRoot.absolutePath, rootFromEnv)
        assertEquals(File(envRoot, "instances").absolutePath, leaseFromEnv)

        // 2. jugg.root.dir property beats JUGG_ROOT_DIR; JUGG_PROCESS_LEASE_DIR beats default <rootDir>/instances.
        val (rootFromProp, leaseFromEnvOverride) = probePathsInSubprocess(
            home = home,
            sysProps = mapOf("jugg.root.dir" to propRoot.absolutePath),
            env = mapOf(
                "JUGG_ROOT_DIR" to envRoot.absolutePath,
                "JUGG_PROCESS_LEASE_DIR" to envLease.absolutePath,
            ),
        )
        assertEquals(propRoot.absolutePath, rootFromProp)
        assertEquals(envLease.absolutePath, leaseFromEnvOverride)

        // 3. jugg.process.lease.dir property beats JUGG_PROCESS_LEASE_DIR env var.
        val (_, leaseFromProp) = probePathsInSubprocess(
            home = home,
            sysProps = mapOf("jugg.process.lease.dir" to propLease.absolutePath),
            env = mapOf(
                "JUGG_ROOT_DIR" to envRoot.absolutePath,
                "JUGG_PROCESS_LEASE_DIR" to envLease.absolutePath,
            ),
        )
        assertEquals(propLease.absolutePath, leaseFromProp)

        // 4. jugg.root.dir alone (normal launcher behavior without JUGG_ROOT_DIR env) keeps ~/.jugg-instances.
        val (rootFromLauncherProp, leaseFromLauncherProp) = probePathsInSubprocess(
            home = home,
            sysProps = mapOf("jugg.root.dir" to propRoot.absolutePath),
        )
        assertEquals(propRoot.absolutePath, rootFromLauncherProp)
        assertEquals(File(home, ".jugg-instances").absolutePath, leaseFromLauncherProp)
    }

    private fun probePathsInSubprocess(
        home: File,
        sysProps: Map<String, String> = emptyMap(),
        env: Map<String, String> = emptyMap(),
    ): Pair<String, String> {
        val command = mutableListOf(
            File(System.getProperty("java.home"), "bin/java").path,
            "-Duser.home=${home.absolutePath}",
        )
        sysProps.forEach { (k, v) -> command += "-D$k=$v" }
        command += listOf("-cp", System.getProperty("java.class.path"), JuggGlobalPathManagerTest::class.java.name)
        val process = ProcessBuilder(command).redirectErrorStream(true).apply {
            environment().remove("JUGG_ROOT_DIR")
            environment().remove("JUGG_PROCESS_LEASE_DIR")
            environment().putAll(env)
        }.start()
        val output = process.inputStream.bufferedReader().readText().trim()
        assertEquals(0, process.waitFor(), "Subprocess probe failed: $output")
        val lines = output.lines()
        assertEquals(2, lines.size, "Unexpected probe output: $output")
        return lines[0] to lines[1]
    }

    companion object {
        @JvmStatic
        fun main(args: Array<String>) {
            println(JuggGlobalPathManager.rootDir.absolutePath)
            println(JuggGlobalPathManager.processLeaseDir.absolutePath)
        }
    }
}
