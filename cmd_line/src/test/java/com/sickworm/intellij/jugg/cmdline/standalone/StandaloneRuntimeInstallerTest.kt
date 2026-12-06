package com.sickworm.intellij.jugg.cmdline.standalone

import com.google.gson.Gson
import com.sickworm.intellij.jugg.project.runtime.JuggProcessLease
import org.junit.Assume.assumeFalse
import org.junit.Test
import java.io.File
import java.io.IOException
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
    fun `standalone launcher honors JUGG_ROOT_DIR override and falls back to installed root`() {
        val root = Files.createTempDirectory("jugg-standalone-root-override").toFile()
        val installedRoot = root.resolve("installed home")
        val binDir = root.resolve("bin")
        val overrideRoot = root.resolve("isolated override")
        StandaloneRuntimeInstaller(installedRoot, binDir)
            .installValidated(bundle(root.resolve("bundle"), "build-1", "runtime"))

        val winScript = binDir.resolve("jugg-standalone.cmd").readText()
        assertTrue(winScript.contains("set \"JUGG_EFFECTIVE_ROOT=${installedRoot.absolutePath.replace("%", "%%")}\""), winScript)
        assertTrue(winScript.contains("if defined JUGG_ROOT_DIR if not \"%JUGG_ROOT_DIR%\"==\"\" set \"JUGG_EFFECTIVE_ROOT=%JUGG_ROOT_DIR%\""), winScript)
        assertTrue(winScript.contains("\"-Djugg.root.dir=%JUGG_EFFECTIVE_ROOT%\""), winScript)
        assertTrue(winScript.contains("\"-Djugg.install.dir=${installedRoot.absolutePath.replace("%", "%%")}\""), winScript)
        assertEquals(winScript, binDir.resolve("jugg-standalone.bat").readText())

        if (!System.getProperty("os.name").startsWith("Windows", ignoreCase = true)) {
            val fakeJava = root.resolve("jdk/bin/java").apply {
                parentFile.mkdirs()
                writeText("#!/bin/sh\nfor arg in \"${'$'}@\"; do printf '%s\\n' \"${'$'}arg\"; done\n")
                setExecutable(true)
            }
            fun runLauncher(rootEnv: String?): String {
                val process = ProcessBuilder(binDir.resolve("jugg-standalone").path, "--stop-all")
                    .redirectErrorStream(true)
                    .apply {
                        environment()["JAVA_HOME"] = fakeJava.parentFile.parent
                        if (rootEnv == null) environment().remove("JUGG_ROOT_DIR")
                        else environment()["JUGG_ROOT_DIR"] = rootEnv
                    }.start()
                val text = process.inputStream.bufferedReader().readText()
                assertEquals(0, process.waitFor(), text)
                return text
            }

            val defaultOutput = runLauncher(null)
            assertTrue(defaultOutput.lines().contains("-Djugg.root.dir=${installedRoot.absolutePath}"), defaultOutput)
            assertTrue(defaultOutput.lines().contains("-Djugg.install.dir=${installedRoot.absolutePath}"), defaultOutput)

            val emptyOutput = runLauncher("")
            assertTrue(emptyOutput.lines().contains("-Djugg.root.dir=${installedRoot.absolutePath}"), emptyOutput)
            assertTrue(emptyOutput.lines().contains("-Djugg.install.dir=${installedRoot.absolutePath}"), emptyOutput)

            val overrideOutput = runLauncher(overrideRoot.absolutePath)
            assertTrue(overrideOutput.lines().contains("-Djugg.root.dir=${overrideRoot.absolutePath}"), overrideOutput)
            assertTrue(overrideOutput.lines().contains("-Djugg.install.dir=${installedRoot.absolutePath}"), overrideOutput)
        }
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

    @Test
    fun `invalid releaseBuildId is rejected before mutating target directories`() {
        val root = Files.createTempDirectory("jugg-standalone-invalid-build-id").toFile()
        val home = root.resolve("home")
        val binDir = root.resolve("bin")
        val installer = StandaloneRuntimeInstaller(home, binDir)
        installer.installValidated(bundle(root.resolve("active"), "build-1", "active"))

        val absEscaped = root.resolve("abs-escaped")
        val invalidIds = listOf(
            "../escaped",
            absEscaped.absolutePath,
            "build-2&calc",
            "build-\$(id)",
            ".",
            "..",
            "build-2.",
        )

        invalidIds.forEachIndexed { index, invalidId ->
            val invalidBundle = bundle(root.resolve("invalid-$index"), invalidId, "invalid-$index")
            assertFailsWith<IllegalStateException>("Expected invalid releaseBuildId to fail: $invalidId") {
                installer.installValidated(invalidBundle)
            }
            assertEquals("build-1", installer.readActiveManifest()?.releaseBuildId)
            assertFalse(
                installer.storageDir.resolve(invalidBundle.manifest.jarFileNames.single()).exists(),
                "JAR should not be published for invalid releaseBuildId: $invalidId",
            )
            assertFalse(home.resolve("standalone/escaped").exists())
            assertFalse(absEscaped.exists())
        }
    }

    @Test
    fun `bundle with missing or symlinked cli is rejected before mutating target directories`() {
        val root = Files.createTempDirectory("jugg-standalone-invalid-cli").toFile()
        val home = root.resolve("home")
        val binDir = root.resolve("bin")
        val installer = StandaloneRuntimeInstaller(home, binDir)
        installer.installValidated(bundle(root.resolve("active"), "build-1", "active"))

        val missingPythonCli = bundle(root.resolve("missing-py"), "build-2", "missing-py").also {
            assertTrue(it.rootDir.resolve("cli/jugg.py").delete())
        }
        assertFailsWith<IllegalStateException> { installer.installValidated(missingPythonCli) }
        assertFalse(installer.storageDir.resolve(missingPythonCli.manifest.jarFileNames.single()).exists())
        assertFalse(home.resolve("standalone/bootstrap/build-2").exists())
        assertFalse(home.resolve("standalone/releases/build-2").exists())
        assertEquals("build-1", installer.readActiveManifest()?.releaseBuildId)

        val missingWindowsLauncher = bundle(root.resolve("missing-cmd"), "build-3", "missing-cmd").also {
            assertTrue(it.rootDir.resolve("cli/jugg.cmd").delete())
        }
        assertFailsWith<IllegalStateException> { installer.installValidated(missingWindowsLauncher) }
        assertFalse(installer.storageDir.resolve(missingWindowsLauncher.manifest.jarFileNames.single()).exists())
        assertFalse(home.resolve("standalone/bootstrap/build-3").exists())
        assertFalse(home.resolve("standalone/releases/build-3").exists())

        if (!System.getProperty("os.name").startsWith("Windows", ignoreCase = true)) {
            val outsideFile = root.resolve("outside.py").apply { writeText("print('outside')") }
            val symlinkCli = bundle(root.resolve("symlink-cli"), "build-4", "symlink-cli").also {
                val target = it.rootDir.resolve("cli/jugg.py")
                assertTrue(target.delete())
                Files.createSymbolicLink(target.toPath(), outsideFile.toPath())
            }
            assertFailsWith<IllegalStateException> { installer.installValidated(symlinkCli) }
            assertFalse(installer.storageDir.resolve(symlinkCli.manifest.jarFileNames.single()).exists())
            assertFalse(home.resolve("standalone/bootstrap/build-4").exists())
            assertFalse(home.resolve("standalone/releases/build-4").exists())
        }
    }

    @Test
    fun `failed python cli replacement preserves existing bin directory`() {
        assumeFalse(System.getProperty("os.name").startsWith("Windows", ignoreCase = true))
        val root = Files.createTempDirectory("jugg-standalone-cli-preserve").toFile()
        val home = root.resolve("home")
        val binDir = root.resolve("bin")
        val installer = StandaloneRuntimeInstaller(home, binDir)
        val firstBundle = bundle(root.resolve("first"), "build-1", "first").also {
            it.rootDir.resolve("cli/py/jugglib.py").apply {
                parentFile.mkdirs()
                writeText("VERSION = 1\n")
            }
        }
        installer.installValidated(firstBundle)

        val secondBundle = bundle(root.resolve("second"), "build-2", "second").also {
            it.rootDir.resolve("cli/jugg.py").writeText("print('jugg-v2')")
            it.rootDir.resolve("cli/py/jugglib.py").apply {
                parentFile.mkdirs()
                writeText("VERSION = 2\n")
            }
        }

        // Simulate a non-removable entry inside bin plus a non-writable parent so replacing home/bin fails.
        val lockedDir = home.resolve("bin/locked").apply { mkdirs() }
        val lockedFile = lockedDir.resolve("keep.txt").apply { writeText("locked") }
        assertTrue(lockedDir.setWritable(false, false))
        assertTrue(home.setWritable(false, false))
        assumeFalse("Test requires non-root permissions so read-only directory blocks rename", home.canWrite())
        try {
            assertFailsWith<IOException> { installer.installValidated(secondBundle) }
        } finally {
            home.setWritable(true, false)
            lockedDir.setWritable(true, false)
        }

        assertEquals(POSIX_PYTHON_LAUNCHER, home.resolve("bin/jugg").readText())
        assertEquals("print('jugg')", home.resolve("bin/jugg.py").readText())
        assertTrue(home.resolve("bin/jugg.py").canExecute())
        assertEquals(WINDOWS_PYTHON_LAUNCHER, home.resolve("bin/jugg.cmd").readText())
        assertEquals("VERSION = 1\n", home.resolve("bin/py/jugglib.py").readText())
        assertEquals("locked", lockedFile.readText())
        assertEquals("build-1", installer.readActiveManifest()?.releaseBuildId)
        val leftoverTempDirs = home.resolve("standalone").listFiles().orEmpty()
            .filter { it.name.startsWith("stage-cli-") || it.name.startsWith("backup-cli-") }
        assertEquals(emptyList(), leftoverTempDirs)
    }

    @Test
    fun `install replaces launcher scripts atomically without mutating previous inodes`() {
        val root = Files.createTempDirectory("jugg-standalone-atomic-launchers").toFile()
        val home = root.resolve("home")
        val binDir = root.resolve("bin")
        val installer = StandaloneRuntimeInstaller(home, binDir)
        val firstBundle = bundle(root.resolve("first"), "build-1", "first").also {
            it.rootDir.resolve("cli/py/obsolete.py").apply {
                parentFile.mkdirs()
                writeText("OBSOLETE = True\n")
            }
        }
        installer.installValidated(firstBundle)

        val snapshotsDir = root.resolve("snapshots").apply { mkdirs() }
        val launcherNames = listOf("jugg-standalone", "jugg-standalone.cmd", "jugg-standalone.bat")
        val snapshotFiles = launcherNames.associateWith { name ->
            val snapshot = snapshotsDir.resolve(name)
            Files.createLink(snapshot.toPath(), binDir.resolve(name).toPath())
            snapshot
        }

        val secondBundle = bundle(root.resolve("second"), "build-2", "second").also {
            it.rootDir.resolve("cli/jugg.py").writeText("print('jugg-v2')")
            it.rootDir.resolve("cli/py/jugglib.py").apply {
                parentFile.mkdirs()
                writeText("VERSION = 2\n")
            }
        }
        installer.installValidated(secondBundle)

        snapshotFiles.forEach { (name, snapshot) ->
            val oldContent = snapshot.readText()
            assertTrue(oldContent.contains("build-1"), "Old inode for $name was overwritten in-place: $oldContent")
            assertFalse(oldContent.contains("build-2"), "Old inode for $name contains new build: $oldContent")
            val newContent = binDir.resolve(name).readText()
            assertTrue(newContent.contains("build-2"), "New launcher $name missing build-2: $newContent")
        }
        assertTrue(binDir.resolve("jugg-standalone").canExecute())
        assertFalse(binDir.listFiles().orEmpty().any { it.name.endsWith(".tmp") })
        assertEquals("print('jugg-v2')", home.resolve("bin/jugg.py").readText())
        assertTrue(home.resolve("bin/jugg.py").canExecute())
        assertTrue(home.resolve("bin/jugg").canExecute())
        assertEquals(WINDOWS_PYTHON_LAUNCHER, home.resolve("bin/jugg.cmd").readText())
        assertEquals("VERSION = 2\n", home.resolve("bin/py/jugglib.py").readText())
        assertFalse(home.resolve("bin/py/obsolete.py").exists())
        val leftoverTempDirs = home.resolve("standalone").listFiles().orEmpty()
            .filter { it.name.startsWith("stage-cli-") || it.name.startsWith("backup-cli-") }
        assertEquals(emptyList(), leftoverTempDirs)
    }

    @Test
    fun `path traversal, unsupported API versions, and symlinked jars in bundle are rejected`() {
        val root = Files.createTempDirectory("jugg-standalone-security").toFile()
        val home = root.resolve("home")
        val binDir = root.resolve("bin")
        val installer = StandaloneRuntimeInstaller(home, binDir)
        installer.installValidated(bundle(root.resolve("active"), "build-1", "active"))

        val badSchema = bundle(root.resolve("bad-schema"), "build-2", "bad-schema").let {
            StandaloneBundle(it.rootDir, it.manifestFile, it.manifest.copy(schemaVersion = 99))
        }
        assertFailsWith<IllegalStateException> { installer.installValidated(badSchema) }
        val badRuntimeApi = bundle(root.resolve("bad-rt"), "build-3", "bad-rt").let {
            StandaloneBundle(it.rootDir, it.manifestFile, it.manifest.copy(runtimeApiVersion = 2))
        }
        assertFailsWith<IllegalStateException> { installer.installValidated(badRuntimeApi) }

        val traversalJar = bundle(root.resolve("trav-jar"), "build-4", "trav-jar").let {
            val badName = "../escape.jar"
            StandaloneBundle(
                it.rootDir,
                it.manifestFile,
                it.manifest.copy(jarFileNames = listOf(badName), jarSha256 = mutableMapOf(badName to "a".repeat(64))),
            )
        }
        assertFailsWith<IllegalStateException> { installer.installValidated(traversalJar) }

        val traversalBootstrap = bundle(root.resolve("trav-boot"), "build-5", "trav-boot").let {
            val badName = "../escape-boot.jar"
            StandaloneBundle(
                it.rootDir,
                it.manifestFile,
                it.manifest.copy(bootstrapFileNames = listOf(badName), bootstrapSha256 = mapOf(badName to "a".repeat(64))),
            )
        }
        assertFailsWith<IllegalStateException> { installer.installValidated(traversalBootstrap) }

        if (!System.getProperty("os.name").startsWith("Windows", ignoreCase = true)) {
            val outsideJar = root.resolve("outside.jar").apply { writeText("symlink-content") }
            val symlinkBundle = bundle(root.resolve("symlink-jar"), "build-6", "symlink-content").also {
                val jarFile = it.rootDir.resolve("jars/${it.manifest.jarFileNames.single()}")
                assertTrue(jarFile.delete())
                Files.createSymbolicLink(jarFile.toPath(), outsideJar.toPath())
            }
            assertFailsWith<IllegalStateException> { installer.installValidated(symlinkBundle) }
        }

        assertEquals("build-1", installer.readActiveManifest()?.releaseBuildId)
    }

    @Test
    fun `immutable jar conflict with tampered or symlinked existing storage file aborts install`() {
        val root = Files.createTempDirectory("jugg-standalone-immutable").toFile()
        val home = root.resolve("home")
        val binDir = root.resolve("bin")
        val installer = StandaloneRuntimeInstaller(home, binDir)
        installer.installValidated(bundle(root.resolve("active"), "build-1", "active"))

        val incoming = bundle(root.resolve("incoming"), "build-2", "real-content")
        val targetJar = installer.storageDir.resolve(incoming.manifest.jarFileNames.single())
        targetJar.writeText("tampered-content")

        val mismatchEx = assertFailsWith<IllegalStateException> { installer.installValidated(incoming) }
        assertTrue(mismatchEx.message!!.contains("conflicts with existing file"))
        assertEquals("build-1", installer.readActiveManifest()?.releaseBuildId)

        if (!System.getProperty("os.name").startsWith("Windows", ignoreCase = true)) {
            val externalTarget = root.resolve("external-real.jar").apply { writeText("real-content") }
            assertTrue(targetJar.delete())
            Files.createSymbolicLink(targetJar.toPath(), externalTarget.toPath())

            val symlinkEx = assertFailsWith<IllegalStateException> { installer.installValidated(incoming) }
            assertTrue(symlinkEx.message!!.contains("conflicts with existing file"))
            assertEquals("build-1", installer.readActiveManifest()?.releaseBuildId)
        }
    }

    @Test
    fun `legacy runtime resource cleanup unlinks symlink without deleting external target directory contents`() {
        assumeFalse(System.getProperty("os.name").startsWith("Windows", ignoreCase = true))
        val root = Files.createTempDirectory("jugg-standalone-legacy-symlink").toFile()
        val juggRoot = root.resolve("home")
        val externalDir = root.resolve("external-precious").apply { mkdirs() }
        val preciousFile = externalDir.resolve("keep.txt").apply { writeText("do-not-delete") }

        val runtimeDir = juggRoot.resolve("runtime").apply { mkdirs() }
        Files.createSymbolicLink(runtimeDir.resolve("linked-external").toPath(), externalDir.toPath())

        StandaloneRuntimeInstaller(juggRoot, root.resolve("bin"))
            .installValidated(bundle(root.resolve("bundle"), "build-1", "runtime"))

        assertFalse(runtimeDir.exists())
        assertTrue(preciousFile.exists(), "External symlink target must stay intact")
        assertEquals("do-not-delete", preciousFile.readText())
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
