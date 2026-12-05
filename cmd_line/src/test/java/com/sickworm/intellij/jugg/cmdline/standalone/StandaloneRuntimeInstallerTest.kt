package com.sickworm.intellij.jugg.cmdline.standalone

import com.google.gson.Gson
import com.sickworm.intellij.jugg.project.runtime.JuggProcessLease
import org.junit.Assume.assumeFalse
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import javax.tools.ToolProvider
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class StandaloneRuntimeInstallerTest {

    @Test
    fun `install commits the selected runtime manifest`() {
        val root = Files.createTempDirectory("jugg-standalone-install").toFile()
        val firstBundle = bundle(root.resolve("first"), "build-1", "first")
        val secondBundle = bundle(root.resolve("second"), "build-2", "second")
        val installer = StandaloneRuntimeInstaller(root.resolve("home"), root.resolve("bin"))

        installer.installValidated(firstBundle)
        installer.installValidated(secondBundle)

        assertEquals("build-2", installer.readActiveManifest()?.releaseBuildId)
        assertEquals("second", installer.storageDir.resolve(secondBundle.manifest.jarFileNames.single()).readText())
        assertTrue(root.resolve("bin/jugg-standalone").canExecute())
        assertTrue(root.resolve("bin/jugg-standalone.cmd").isFile)
        assertTrue(root.resolve("bin/jugg-standalone").readText().contains("JAVA_HOME"))
        assertTrue(root.resolve("bin/jugg-standalone").readText().contains("command -v java"))
        assertTrue(root.resolve("bin/jugg-standalone.cmd").readText().contains("%JAVA_HOME%\\bin\\java.exe"))
        assertTrue(root.resolve("bin/jugg-standalone.cmd").readText().contains("where java"))
        assertEquals(POSIX_PYTHON_LAUNCHER, root.resolve("home/bin/jugg").readText())
        assertEquals(WINDOWS_PYTHON_LAUNCHER, root.resolve("home/bin/jugg.cmd").readText())
        assertTrue(root.resolve("home/bin/jugg.py").canExecute())
    }

    @Test
    fun `install removes legacy runtime resources and preserves shared resources`() {
        val root = Files.createTempDirectory("jugg-standalone-resource-migration").toFile()
        val juggRoot = root.resolve("home")
        juggRoot.resolve("runtime/old-version/deployer/quail/installer").apply {
            parentFile.mkdirs()
            writeText("legacy")
        }
        val sharedResource = juggRoot.resolve("resources/tools/aapt2").apply {
            parentFile.mkdirs()
            writeText("shared")
        }

        StandaloneRuntimeInstaller(juggRoot, root.resolve("bin"))
            .installValidated(bundle(root.resolve("bundle"), "build-1", "runtime"))

        assertFalse(juggRoot.resolve("runtime").exists())
        assertEquals("shared", sharedResource.readText())
    }

    @Test
    fun `standalone launcher raises file descriptor limit for java`() {
        assumeFalse(System.getProperty("os.name").startsWith("Windows", ignoreCase = true))
        val root = Files.createTempDirectory("jugg-standalone-nofile").toFile()
        val binDir = root.resolve("bin")
        val fakeJava = root.resolve("jdk/bin/java").apply {
            parentFile.mkdirs()
            writeText("#!/bin/sh\nprintf 'java max open files: %s\\n' \"${'$'}(ulimit -Sn)\"\n")
            setExecutable(true)
        }
        StandaloneRuntimeInstaller(root.resolve("home"), binDir)
            .installValidated(bundle(root.resolve("bundle"), "build-1", "runtime"))

        val process = ProcessBuilder(
            "/bin/sh", "-c", "ulimit -Sn 256; exec \"${'$'}1\"", "sh", binDir.resolve("jugg-standalone").path,
        ).redirectErrorStream(true).apply {
            environment()["JAVA_HOME"] = fakeJava.parentFile.parent
        }.start()
        val output = process.inputStream.bufferedReader().readText()

        assertEquals(0, process.waitFor())
        assertTrue(output.contains("Jugg standalone max open files: 65536"), output)
        assertTrue(output.contains("java max open files: 65536"), output)
    }

    @Test
    fun `invalid bundle does not replace active manifest`() {
        val root = Files.createTempDirectory("jugg-standalone-invalid").toFile()
        val installer = StandaloneRuntimeInstaller(root.resolve("home"), root.resolve("bin"))
        val active = bundle(root.resolve("active"), "build-1", "active")
        installer.installValidated(active)
        val invalid = bundle(root.resolve("invalid"), "build-2", "invalid").also {
            it.manifest.jarSha256[it.manifest.jarFileNames.single()] = "0".repeat(64)
            it.manifestFile.writeText(Gson().toJson(it.manifest))
        }

        assertFailsWith<IllegalStateException> { installer.installValidated(invalid) }

        assertEquals("build-1", installer.readActiveManifest()?.releaseBuildId)
        assertFalse(installer.storageDir.resolve(invalid.manifest.jarFileNames.single()).exists())
    }

    @Test
    fun `install stops the running standalone daemon`() {
        val root = Files.createTempDirectory("jugg-standalone-stop").toFile()
        val juggRoot = root.resolve("home")
        val daemon = startFakeStandaloneDaemon(root.resolve("daemon"), juggRoot)
        try {
            StandaloneRuntimeInstaller(juggRoot, root.resolve("bin"))
                .installValidated(bundle(root.resolve("bundle"), "build-1", "runtime"))

            assertTrue(daemon.waitFor(5, TimeUnit.SECONDS))
        } finally {
            daemon.destroyForcibly()
        }
    }

    @Test
    fun `install stops lease-backed daemon without bootstrap arguments and spares control invocations`() {
        val temp = Files.createTempDirectory("jugg-standalone-lease-stop").toFile()
        val isolatedHome = temp.resolve("user-home").apply { mkdirs() }
        val juggRoot = temp.resolve("jugg-root").apply { mkdirs() }
        val foreignRoot = temp.resolve("foreign-root").apply { mkdirs() }
        val bundleDir = temp.resolve("bundle")
        bundle(bundleDir, "build-1", "runtime")
        val targetLeaseDaemon = startLeaseHolder(isolatedHome, "standalone", juggRoot)
        val foreignLeaseDaemon = startLeaseHolder(isolatedHome, "standalone", foreignRoot)
        val verifyControl = startFakeStandaloneControl(temp.resolve("control"), juggRoot, "--verify")
        try {
            val java = File(System.getProperty("java.home"), "bin/java")
            val installProcess = ProcessBuilder(
                java.path,
                "-Duser.home=${isolatedHome.path}",
                "-cp",
                System.getProperty("java.class.path"),
                StandaloneRuntimeInstallerTest::class.java.name,
                "install",
                juggRoot.path,
                temp.resolve("bin").path,
                bundleDir.path,
            ).redirectErrorStream(true).start()
            assertTrue(installProcess.waitFor(20, TimeUnit.SECONDS), "Isolated installer timed out")
            val output = installProcess.inputStream.bufferedReader().readText()
            assertEquals(0, installProcess.exitValue(), output)

            assertTrue(targetLeaseDaemon.waitFor(5, TimeUnit.SECONDS), "Lease-backed daemon should be stopped on install")
            assertFalse(foreignLeaseDaemon.waitFor(200, TimeUnit.MILLISECONDS), "Foreign-root lease daemon must stay alive")
            assertFalse(verifyControl.waitFor(200, TimeUnit.MILLISECONDS), "Control --verify process must stay alive")
        } finally {
            listOf(targetLeaseDaemon, foreignLeaseDaemon, verifyControl).forEach {
                it.destroyForcibly()
                it.waitFor(5, TimeUnit.SECONDS)
            }
            temp.deleteRecursively()
        }
    }

    @Test
    fun `install can downgrade runtime and change channel`() {
        val root = Files.createTempDirectory("jugg-standalone-takeover").toFile()
        val installer = StandaloneRuntimeInstaller(root.resolve("home"), root.resolve("bin"))
        val current = bundle(root.resolve("current"), "build-2", "current")
        installer.installValidated(current)
        val older = bundle(root.resolve("older"), "build-1", "older")
        val beta = bundle(root.resolve("beta"), "build-3", "beta").let {
            StandaloneBundle(it.rootDir, it.manifestFile, it.manifest.copy(releaseChannel = "beta"))
        }

        installer.installValidated(older)
        assertEquals("build-1", installer.readActiveManifest()?.releaseBuildId)
        installer.installValidated(beta)

        assertEquals("build-3", installer.readActiveManifest()?.releaseBuildId)
        assertEquals("beta", installer.readActiveManifest()?.releaseChannel)
    }

    private fun bundle(dir: File, buildId: String, content: String): StandaloneBundle {
        val jarsDir = dir.resolve("jars").apply { mkdirs() }
        dir.resolve("cli").apply {
            mkdirs()
            resolve("jugg.py").writeText("print('jugg')")
            resolve("jugg").writeText(POSIX_PYTHON_LAUNCHER)
            resolve("jugg.cmd").writeText(WINDOWS_PYTHON_SOURCE)
        }
        val bootstrapDir = dir.resolve("bootstrap").apply { mkdirs() }
        val bootstrap = "bootstrap".toByteArray()
        val bootstrapHash = MessageDigest.getInstance("SHA-256").digest(bootstrap).joinToString("") { "%02x".format(it) }
        bootstrapDir.resolve("standalone-bootstrap.jar").writeBytes(bootstrap)
        val bytes = content.toByteArray()
        val hash = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
        val jarName = "runtime-$hash.jar"
        jarsDir.resolve(jarName).writeBytes(bytes)
        val manifest = StandaloneRuntimeManifest(
            schemaVersion = 1,
            runtimeApiVersion = 1,
            bootstrapApiVersion = 1,
            targetVersion = "4.0",
            releaseBuildId = buildId,
            releaseChannel = "stable",
            toolingReleaseBuildId = buildId,
            managedBy = "external",
            jarFileNames = listOf(jarName),
            jarSha256 = mutableMapOf(jarName to hash),
            bootstrapFileNames = listOf("standalone-bootstrap.jar"),
            bootstrapSha256 = mapOf("standalone-bootstrap.jar" to bootstrapHash),
        )
        val manifestFile = dir.resolve("standalone_bundle_manifest.json").apply { writeText(Gson().toJson(manifest)) }
        return StandaloneBundle(dir, manifestFile, manifest)
    }

    private fun startFakeStandaloneDaemon(dir: File, juggRoot: File): Process {
        val source = dir.resolve("src/com/sickworm/intellij/jugg/bootstrap/StandaloneBootstrap.java")
        val classes = dir.resolve("classes").apply { mkdirs() }
        val readyFile = dir.resolve("ready")
        source.parentFile.mkdirs()
        source.writeText("""
            package com.sickworm.intellij.jugg.bootstrap;
            public final class StandaloneBootstrap {
                public static void main(String[] args) throws Exception {
                    java.nio.file.Files.writeString(java.nio.file.Path.of(args[0]), "ready");
                    Thread.sleep(Long.MAX_VALUE);
                }
            }
        """.trimIndent())
        val compiler = checkNotNull(ToolProvider.getSystemJavaCompiler())
        assertEquals(0, compiler.run(null, null, null, "-d", classes.path, source.path))
        val java = File(System.getProperty("java.home"), "bin/java")
        val process = ProcessBuilder(java.path, "-Djugg.root.dir=${juggRoot.path}", "-cp", classes.path,
            "com.sickworm.intellij.jugg.bootstrap.StandaloneBootstrap", readyFile.path).start()
        repeat(100) {
            if (readyFile.isFile) return process
            Thread.sleep(20)
        }
        process.destroyForcibly()
        error("Fake standalone daemon did not start")
    }

    private fun startFakeStandaloneControl(dir: File, juggRoot: File, controlArg: String): Process {
        val source = dir.resolve("src/com/sickworm/intellij/jugg/bootstrap/StandaloneBootstrap.java")
        val classes = dir.resolve("classes").apply { mkdirs() }
        val readyFile = dir.resolve("ready")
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
        val java = File(System.getProperty("java.home"), "bin/java")
        val process = ProcessBuilder(
            java.path,
            "-Djugg.root.dir=${juggRoot.path}",
            "-Dfake.ready=${readyFile.path}",
            "-cp",
            classes.path,
            "com.sickworm.intellij.jugg.bootstrap.StandaloneBootstrap",
            controlArg,
        ).start()
        repeat(100) {
            if (readyFile.isFile) return process
            Thread.sleep(20)
        }
        process.destroyForcibly()
        error("Fake standalone control process did not start")
    }

    private fun startLeaseHolder(isolatedHome: File, type: String, root: File): Process {
        val java = File(System.getProperty("java.home"), "bin/java")
        val process = ProcessBuilder(
            java.path,
            "-Duser.home=${isolatedHome.path}",
            "-cp",
            System.getProperty("java.class.path"),
            StandaloneRuntimeInstallerTest::class.java.name,
            "lease",
            type,
            root.path,
        ).redirectErrorStream(true).start()
        assertEquals("ready", process.inputStream.bufferedReader().readLine())
        return process
    }

    companion object {
        private const val POSIX_PYTHON_LAUNCHER = "#!/bin/sh\nbundle-python-launcher\n"
        private const val WINDOWS_PYTHON_SOURCE = "@echo off\nbundle-python-launcher\n"
        private const val WINDOWS_PYTHON_LAUNCHER = "@echo off\r\nbundle-python-launcher\r\n"

        @JvmStatic
        fun main(args: Array<String>) {
            when (args[0]) {
                "lease" -> {
                    JuggProcessLease.acquire(args[1], File(args[2])).use {
                        println("ready")
                        System.`in`.read()
                    }
                }
                "install" -> {
                    val installer = StandaloneRuntimeInstaller(File(args[1]), File(args[2]))
                    installer.installValidated(StandaloneBundle.read(File(args[3])))
                }
                else -> error("Unknown mode: ${args[0]}")
            }
        }
    }
}
