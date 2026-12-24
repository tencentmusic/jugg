package com.sickworm.intellij.jugg.ide.logic

import com.google.gson.Gson
import com.sickworm.intellij.jugg.project.runtime.StandaloneHotUpdateManifest
import com.sickworm.intellij.jugg.server.JuggHotUpdateManager
import com.sickworm.intellij.jugg.server.JuggServer
import com.sickworm.intellij.jugg.server.protocols.HotUpdateData
import com.sickworm.intellij.jugg.server.protocols.JarFileInfo
import org.mockito.kotlin.any
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.mock
import java.io.File
import java.net.URL
import java.nio.file.Files
import java.security.MessageDigest
import java.util.Enumeration
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import javax.tools.ToolProvider
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class StandaloneBundleInstallServiceTest {

    @Test
    fun `installer failure includes process output`() {
        val message = StandaloneBundleInstallService.installerFailureMessage(
            exitCode = 1,
            output = "Standalone runtime build-1 would downgrade the active runtime",
        )

        assertContains(message, "Standalone Bundle installer exited with 1")
        assertContains(message, "would downgrade the active runtime")
    }

    @Test
    fun `idea managed runtime updates when embedded bundle is newer`() {
        val rootDir = Files.createTempDirectory("jugg-standalone-tooling-update").toFile()
        seedInstalledTooling(rootDir, "tooling-1")
        assertTrue(StandaloneBundleInstallService.shouldInstallRuntime(
            isCliInstalled = true,
            activeManifest = manifest("tooling-1", "tooling-1", "idea", targetVersion = "4.0.6-release"),
            bundledManifest = manifest("tooling-2", "tooling-2", "external", targetVersion = "4.0.7-release"),
            juggRootDir = rootDir,
        ))
    }

    @Test
    fun `missing idea runtime is installed when cli already exists`() {
        val rootDir = Files.createTempDirectory("jugg-standalone-missing-runtime").toFile()
        assertTrue(StandaloneBundleInstallService.shouldInstallRuntime(
            isCliInstalled = true,
            activeManifest = null,
            bundledManifest = manifest("tooling-1", "tooling-1", "external"),
            juggRootDir = rootDir,
        ))
    }

    @Test
    fun `runtime is not installed before cli setup`() {
        val rootDir = Files.createTempDirectory("jugg-standalone-no-cli").toFile()
        assertFalse(StandaloneBundleInstallService.shouldInstallRuntime(
            isCliInstalled = false,
            activeManifest = null,
            bundledManifest = manifest("tooling-1", "tooling-1", "external"),
            juggRootDir = rootDir,
        ))
    }

    @Test
    fun `compatible hot update remains active for the same embedded tooling build`() {
        val rootDir = Files.createTempDirectory("jugg-standalone-hot-update-active").toFile()
        seedInstalledTooling(rootDir, "tooling-1")
        assertFalse(StandaloneBundleInstallService.shouldInstallRuntime(
            isCliInstalled = true,
            activeManifest = manifest("hot-update-2", "tooling-1", "idea"),
            bundledManifest = manifest("tooling-1", "tooling-1", "external"),
            juggRootDir = rootDir,
        ))
    }

    @Test
    fun `idea managed runtime reinstalls when declared tooling is missing on disk`() {
        val rootDir = Files.createTempDirectory("jugg-standalone-missing-tooling").toFile()
        assertTrue(StandaloneBundleInstallService.shouldInstallRuntime(
            isCliInstalled = true,
            activeManifest = manifest("hot-update-2", "tooling-1", "idea"),
            bundledManifest = manifest("tooling-1", "tooling-1", "external"),
            juggRootDir = rootDir,
        ))
    }

    @Test
    fun `external runtime updates when embedded bundle is newer by version or build id`() {
        val rootDir = Files.createTempDirectory("jugg-standalone-external-upgrade").toFile()
        seedInstalledTooling(rootDir, "20261208073532479-4c4b51f89282")
        assertTrue(StandaloneBundleInstallService.shouldInstallRuntime(
            isCliInstalled = true,
            activeManifest = manifest(
                releaseBuildId = "20261208073532479-4c4b51f89282",
                toolingReleaseBuildId = "20261208073532479-4c4b51f89282",
                managedBy = "external",
                targetVersion = "4.0.6-SNAPSHOT",
            ),
            bundledManifest = manifest(
                releaseBuildId = "20261209084450446-a113cf8567cb",
                toolingReleaseBuildId = "20261209084450446-a113cf8567cb",
                managedBy = "external",
                targetVersion = "4.0.7-release",
            ),
            juggRootDir = rootDir,
        ))
        assertTrue(StandaloneBundleInstallService.shouldInstallRuntime(
            isCliInstalled = true,
            activeManifest = manifest(
                releaseBuildId = "20261208073532479-4c4b51f89282",
                toolingReleaseBuildId = "20261208073532479-4c4b51f89282",
                managedBy = "external",
                targetVersion = "4.0.7-SNAPSHOT",
            ),
            bundledManifest = manifest(
                releaseBuildId = "20261209084450446-a113cf8567cb",
                toolingReleaseBuildId = "20261209084450446-a113cf8567cb",
                managedBy = "external",
                targetVersion = "4.0.7-release",
            ),
            juggRootDir = rootDir,
        ))
    }

    @Test
    fun `newer active runtime is not downgraded automatically regardless of ownership`() {
        val rootDir = Files.createTempDirectory("jugg-standalone-no-downgrade").toFile()
        seedInstalledTooling(rootDir, "20261209084450446-a113cf8567cb")
        listOf("external", "idea").forEach { managedBy ->
            assertFalse(StandaloneBundleInstallService.shouldInstallRuntime(
                isCliInstalled = true,
                activeManifest = manifest(
                    releaseBuildId = "20261209084450446-a113cf8567cb",
                    toolingReleaseBuildId = "20261209084450446-a113cf8567cb",
                    managedBy = managedBy,
                    targetVersion = "4.0.7-release",
                ),
                bundledManifest = manifest(
                    releaseBuildId = "20261208073532479-4c4b51f89282",
                    toolingReleaseBuildId = "20261208073532479-4c4b51f89282",
                    managedBy = "external",
                    targetVersion = "4.0.6-release",
                ),
                juggRootDir = rootDir,
            ))
            assertFalse(StandaloneBundleInstallService.shouldInstallRuntime(
                isCliInstalled = true,
                activeManifest = manifest(
                    releaseBuildId = "20261209084450446-a113cf8567cb",
                    toolingReleaseBuildId = "20261209084450446-a113cf8567cb",
                    managedBy = managedBy,
                    targetVersion = "4.0.7-release",
                ),
                bundledManifest = manifest(
                    releaseBuildId = "20261209070000000-000000000001",
                    toolingReleaseBuildId = "20261209070000000-000000000001",
                    managedBy = "external",
                    targetVersion = "4.0.7-release",
                ),
                juggRootDir = rootDir,
            ))
        }
    }

    @Test
    fun `hot update before first standalone install does not block initial tooling install`() {
        val rootDir = Files.createTempDirectory("jugg-standalone-first-install").toFile()
        val idea = "idea".toByteArray()
        val standalone = "standalone".toByteArray()
        val server = downloadServer(mapOf(
            "https://server/idea.jar" to idea,
            "https://server/standalone.jar" to standalone,
        ))
        val manager = JuggHotUpdateManager(server, "tooling-1", rootDir.resolve("hot_update"), mock())
        manager.prepareUpdate(HotUpdateData(
            isNeedUpdate = true,
            targetVersion = "4.1.0",
            updateInfo = null,
            jarFileInfos = listOf(JarFileInfo("idea.jar", "https://server/idea.jar", idea.md5())),
            isNeedReinstall = false,
            standaloneJarFileInfos = listOf(JarFileInfo("standalone.jar", "https://server/standalone.jar", standalone.md5())),
            releaseBuildId = "release-2",
            releaseChannel = "stable",
        ))

        val activeManifest = manager.standaloneLoadManifestFile.takeIf(File::isFile)?.let {
            Gson().fromJson(it.readText(), StandaloneHotUpdateManifest::class.java)
        }
        assertTrue(StandaloneBundleInstallService.shouldInstallRuntime(
            isCliInstalled = true,
            activeManifest = activeManifest,
            bundledManifest = manifest("tooling-1", "tooling-1", "external"),
            juggRootDir = rootDir,
        ))
    }

    @Test
    fun `newer hot update upgrades external standalone runtime without triggering older bundle reinstall`() {
        val rootDir = Files.createTempDirectory("jugg-standalone-external-hot-update").toFile()
        seedInstalledTooling(rootDir, "20261208070000000-ext1")
        val idea = "idea".toByteArray()
        val standalone = "standalone".toByteArray()
        val server = downloadServer(mapOf(
            "https://server/idea.jar" to idea,
            "https://server/standalone.jar" to standalone,
        ))
        val manager = JuggHotUpdateManager(server, "20261209070000000-tool2", rootDir.resolve("hot_update"), mock())
        manager.standaloneLoadManifestFile.parentFile?.mkdirs()
        manager.standaloneLoadManifestFile.writeText(Gson().toJson(manifest(
            releaseBuildId = "20261208070000000-ext1",
            toolingReleaseBuildId = "20261208070000000-ext1",
            managedBy = "external",
            targetVersion = "4.0.0-SNAPSHOT",
        )))

        manager.prepareUpdate(HotUpdateData(
            isNeedUpdate = true,
            targetVersion = "4.1.0",
            updateInfo = null,
            jarFileInfos = listOf(JarFileInfo("idea.jar", "https://server/idea.jar", idea.md5())),
            isNeedReinstall = false,
            standaloneJarFileInfos = listOf(JarFileInfo("standalone.jar", "https://server/standalone.jar", standalone.md5())),
            releaseBuildId = "20261210070000000-rel2",
            releaseChannel = "stable",
        ))

        val activeManifest = Gson().fromJson(
            manager.standaloneLoadManifestFile.readText(),
            StandaloneHotUpdateManifest::class.java,
        )
        assertEquals("4.1.0", activeManifest.targetVersion)
        assertEquals("20261210070000000-rel2", activeManifest.releaseBuildId)
        assertFalse(StandaloneBundleInstallService.shouldInstallRuntime(
            isCliInstalled = true,
            activeManifest = activeManifest,
            bundledManifest = manifest(
                releaseBuildId = "20261209070000000-tool2",
                toolingReleaseBuildId = "20261209070000000-tool2",
                managedBy = "external",
                targetVersion = "4.0.7-release",
            ),
            juggRootDir = rootDir,
        ))
    }

    @Test
    fun `install propagates ide java home when JAVA_HOME is unset and java is not on PATH`() {
        val workDir = Files.createTempDirectory("jugg-install-no-java-home").toFile()
        try {
            val expectedJavaHome = System.getProperty("java.home")
            val expectedJavaBin = File(expectedJavaHome, if (isWindows()) "bin/java.exe" else "bin/java").path
            val recordFile = workDir.resolve("recorded-env.txt")
            val result = runInstallInIsolatedProcess(
                workDir = workDir,
                recordFile = recordFile,
                configureEnvironment = { env ->
                    env.remove("JAVA_HOME")
                    if (!isWindows()) {
                        env["PATH"] = createMinimalPosixPath(workDir.resolve("minimal-bin")).absolutePath
                    }
                },
            )

            assertEquals(0, result.exitCode, result.output)
            val recorded = parseRecordedValues(recordFile)
            assertEquals(expectedJavaHome, recorded["JAVA_HOME"])
            assertEquals(expectedJavaBin, recorded["JAVA_CMD"])
            assertEquals("--managed-by=idea", recorded["ARGS"])
        } finally {
            workDir.deleteRecursively()
        }
    }

    @Test
    fun `install overrides incompatible JAVA_HOME with ide java home`() {
        val workDir = Files.createTempDirectory("jugg-install-incompatible-java-home").toFile()
        try {
            val expectedJavaHome = System.getProperty("java.home")
            val expectedJavaBin = File(expectedJavaHome, if (isWindows()) "bin/java.exe" else "bin/java").path
            val incompatibleJdk = createIncompatibleJdk(workDir.resolve("jdk8"))
            val recordFile = workDir.resolve("recorded-env.txt")
            val result = runInstallInIsolatedProcess(
                workDir = workDir,
                recordFile = recordFile,
                configureEnvironment = { env ->
                    env["JAVA_HOME"] = incompatibleJdk.absolutePath
                    if (!isWindows()) {
                        env["PATH"] = createMinimalPosixPath(workDir.resolve("minimal-bin")).absolutePath
                    }
                },
            )

            assertEquals(0, result.exitCode, result.output)
            val recorded = parseRecordedValues(recordFile)
            assertEquals(expectedJavaHome, recorded["JAVA_HOME"])
            assertEquals(expectedJavaBin, recorded["JAVA_CMD"])
        } finally {
            workDir.deleteRecursively()
        }
    }

    @Test
    fun `install preserves inherited JAVA_HOME when ide java home lacks javac`() {
        val workDir = Files.createTempDirectory("jugg-install-jre-only-ide").toFile()
        try {
            val inheritedJavaHome = System.getProperty("java.home")
            val expectedJavaBin = File(inheritedJavaHome, if (isWindows()) "bin/java.exe" else "bin/java").path
            val jreOnlyHome = createJreOnlyHome(workDir.resolve("jre-only"))
            val recordFile = workDir.resolve("recorded-env.txt")
            val result = runInstallInIsolatedProcess(
                workDir = workDir,
                recordFile = recordFile,
                ideJavaHomeOverride = jreOnlyHome,
                configureEnvironment = { env ->
                    env["JAVA_HOME"] = inheritedJavaHome
                    if (!isWindows()) {
                        env["PATH"] = createMinimalPosixPath(workDir.resolve("minimal-bin")).absolutePath
                    }
                },
            )

            assertEquals(0, result.exitCode, result.output)
            val recorded = parseRecordedValues(recordFile)
            assertEquals(inheritedJavaHome, recorded["JAVA_HOME"])
            assertEquals(expectedJavaBin, recorded["JAVA_CMD"])
        } finally {
            workDir.deleteRecursively()
        }
    }

    @Test
    fun `install preserves inherited JAVA_HOME when ide jvm lacks system java compiler`() {
        val workDir = Files.createTempDirectory("jugg-install-no-jdk-compiler").toFile()
        try {
            val realJavaHome = System.getProperty("java.home")
            val inheritedJavaHome = File(realJavaHome, ".").path
            val expectedJavaBin = File(inheritedJavaHome, if (isWindows()) "bin/java.exe" else "bin/java").path
            val recordFile = workDir.resolve("recorded-env.txt")
            val result = runInstallInIsolatedProcess(
                workDir = workDir,
                recordFile = recordFile,
                extraJvmArgs = listOf("--limit-modules", "java.base,java.compiler,jdk.unsupported"),
                configureEnvironment = { env ->
                    env["JAVA_HOME"] = inheritedJavaHome
                    if (!isWindows()) {
                        env["PATH"] = createMinimalPosixPath(workDir.resolve("minimal-bin")).absolutePath
                    }
                },
            )

            assertEquals(0, result.exitCode, result.output)
            val recorded = parseRecordedValues(recordFile)
            assertEquals(inheritedJavaHome, recorded["JAVA_HOME"])
            assertEquals(expectedJavaBin, recorded["JAVA_CMD"])
        } finally {
            workDir.deleteRecursively()
        }
    }

    @Test
    fun `install propagates ide java home when custom system class loader hides ToolProvider compiler`() {
        val workDir = Files.createTempDirectory("jugg-install-custom-syscl").toFile()
        try {
            val expectedJavaHome = System.getProperty("java.home")
            val expectedJavaBin = File(expectedJavaHome, if (isWindows()) "bin/java.exe" else "bin/java").path
            val recordFile = workDir.resolve("recorded-env.txt")
            val result = runInstallInIsolatedProcess(
                workDir = workDir,
                recordFile = recordFile,
                extraJvmArgs = listOf(
                    "-Djava.system.class.loader=${PlatformParentSystemClassLoader::class.java.name}",
                ),
                configureEnvironment = { env ->
                    env.remove("JAVA_HOME")
                    if (!isWindows()) {
                        env["PATH"] = createMinimalPosixPath(workDir.resolve("minimal-bin")).absolutePath
                    }
                },
            )

            assertEquals(0, result.exitCode, result.output)
            val recorded = parseRecordedValues(recordFile)
            assertEquals(expectedJavaHome, recorded["JAVA_HOME"])
            assertEquals(expectedJavaBin, recorded["JAVA_CMD"])
            assertEquals("--managed-by=idea", recorded["ARGS"])
        } finally {
            workDir.deleteRecursively()
        }
    }

    private fun runInstallInIsolatedProcess(
        workDir: File,
        recordFile: File,
        extraJvmArgs: List<String> = emptyList(),
        ideJavaHomeOverride: File? = null,
        configureEnvironment: (MutableMap<String, String>) -> Unit,
    ): ProcessResult {
        val bundle = createBundle(workDir.resolve("jugg-standalone-4.0.0.zip"))
        val pluginLibDir = workDir.resolve("plugin-lib").apply { mkdirs() }
        val juggRootDir = workDir.resolve("jugg-root").apply { mkdirs() }
        val argFile = workDir.resolve("java-args.txt").apply {
            val escapedClasspath = System.getProperty("java.class.path")
                .replace("\\", "\\\\")
                .replace("\"", "\\\"")
            writeText("-cp\n\"$escapedClasspath\"\n")
        }
        val javaBin = File(System.getProperty("java.home"), if (isWindows()) "bin/java.exe" else "bin/java")
        val command = buildList {
            add(javaBin.absolutePath)
            addAll(extraJvmArgs)
            add("-Djugg.root.dir=${juggRootDir.absolutePath}")
            add("@${argFile.absolutePath}")
            add(StandaloneBundleInstallServiceTest::class.java.name)
            add(bundle.absolutePath)
            add(pluginLibDir.absolutePath)
            ideJavaHomeOverride?.let { add(it.absolutePath) }
        }
        val process = ProcessBuilder(command).apply {
            redirectErrorStream(true)
            configureEnvironment(environment())
            environment()[RECORD_FILE_ENV] = recordFile.absolutePath
        }.start()
        val output = process.inputStream.bufferedReader().use { it.readText() }
        val finished = process.waitFor(30, TimeUnit.SECONDS)
        if (!finished) {
            process.destroyForcibly()
            error("Isolated install process timed out:\n$output")
        }
        return ProcessResult(process.exitValue(), output)
    }

    private fun createBundle(target: File): File {
        val manifest = mapOf(
            "schemaVersion" to 1,
            "runtimeApiVersion" to 1,
            "bootstrapApiVersion" to 1,
            "targetVersion" to "4.0.0-SNAPSHOT",
            "releaseBuildId" to "build-1",
            "releaseChannel" to "snapshot",
            "toolingReleaseBuildId" to "build-1",
            "managedBy" to "external",
            "jarFileNames" to emptyList<String>(),
            "jarSha256" to emptyMap<String, String>(),
            "bootstrapFileNames" to emptyList<String>(),
            "bootstrapSha256" to emptyMap<String, String>(),
        )
        val installSh = """
            #!/bin/sh
            set -eu
            DIR=${'$'}(CDPATH= cd -- "${'$'}(dirname -- "${'$'}0")" && pwd)
            if [ -n "${'$'}{JAVA_HOME:-}" ] && [ -x "${'$'}JAVA_HOME/bin/java" ]; then
              JAVA_CMD="${'$'}JAVA_HOME/bin/java"
            elif command -v java >/dev/null 2>&1; then
              JAVA_CMD=java
            else
              echo "jugg-standalone: Java was not found. Set JAVA_HOME or add java to PATH." >&2
              exit 127
            fi
            {
              printf 'JAVA_HOME=%s\n' "${'$'}{JAVA_HOME:-}"
              printf 'JAVA_CMD=%s\n' "${'$'}JAVA_CMD"
              printf 'ARGS=%s\n' "${'$'}*"
            } > "${'$'}$RECORD_FILE_ENV"
            exec "${'$'}JAVA_CMD" -version
        """.trimIndent() + "\n"
        val installCmd = """
            @echo off
            setlocal
            if defined JAVA_HOME if exist "%JAVA_HOME%\bin\java.exe" (
              set "JAVA_EXE=%JAVA_HOME%\bin\java.exe"
              goto run
            )
            where java >nul 2>nul
            if errorlevel 1 (
              echo jugg-standalone: Java was not found. Set JAVA_HOME or add java to PATH. 1>&2
              exit /b 127
            )
            set "JAVA_EXE=java"
            :run
            (
              echo JAVA_HOME=%JAVA_HOME%
              echo JAVA_CMD=%JAVA_EXE%
              echo ARGS=%*
            ) > "%$RECORD_FILE_ENV%"
            "%JAVA_EXE%" -version
            exit /b %ERRORLEVEL%
        """.trimIndent().replace("\n", "\r\n") + "\r\n"

        ZipOutputStream(target.outputStream()).use { zip ->
            zip.writeEntry("standalone_bundle_manifest.json", Gson().toJson(manifest).toByteArray())
            zip.writeEntry("install.sh", installSh.toByteArray())
            zip.writeEntry("install.cmd", installCmd.toByteArray())
        }
        return target
    }

    private fun createIncompatibleJdk(jdkDir: File): File {
        val binDir = jdkDir.resolve("bin").apply { mkdirs() }
        if (isWindows()) {
            binDir.resolve("java.exe").writeText("not-a-valid-pe-executable")
        } else {
            binDir.resolve("java").apply {
                writeText(
                    "#!/bin/sh\n" +
                        "echo \"java.lang.UnsupportedClassVersionError: incompatible JDK 8\" >&2\n" +
                        "exit 1\n",
                )
                setExecutable(true)
            }
        }
        return jdkDir
    }

    private fun createJreOnlyHome(jreDir: File): File {
        val binDir = jreDir.resolve("bin").apply { mkdirs() }
        if (isWindows()) {
            binDir.resolve("java.exe").writeText("not-a-complete-jdk")
        } else {
            binDir.resolve("java").apply {
                writeText(
                    "#!/bin/sh\n" +
                        "echo \"A complete JDK 11+ is required to install Jugg standalone\" >&2\n" +
                        "exit 1\n",
                )
                setExecutable(true)
            }
        }
        return jreDir
    }

    private fun createMinimalPosixPath(dir: File): File {
        dir.mkdirs()
        for (tool in listOf("sh", "dirname")) {
            val resolved = resolveToolOnPath(tool)
            Files.createSymbolicLink(dir.resolve(tool).toPath(), resolved.toPath())
        }
        return dir
    }

    private fun resolveToolOnPath(tool: String): File {
        val pathEntries = System.getenv("PATH").orEmpty().split(File.pathSeparatorChar)
        val candidates = pathEntries.filter { it.isNotBlank() }.map { File(it, tool) } +
            listOf(File("/bin", tool), File("/usr/bin", tool))
        return candidates.firstOrNull { it.isFile && it.canExecute() }
            ?: error("Required POSIX tool '$tool' was not found on PATH")
    }

    private fun parseRecordedValues(recordFile: File): Map<String, String> {
        assertTrue(recordFile.isFile, "Expected installer script to write $recordFile")
        return recordFile.readLines()
            .filter { it.contains('=') }
            .associate { line ->
                val separator = line.indexOf('=')
                line.substring(0, separator) to line.substring(separator + 1).trim()
            }
    }

    private fun ZipOutputStream.writeEntry(name: String, content: ByteArray) {
        putNextEntry(ZipEntry(name))
        write(content)
        closeEntry()
    }

    private fun isWindows(): Boolean = System.getProperty("os.name").lowercase().contains("win")

    private data class ProcessResult(val exitCode: Int, val output: String)

    private fun seedInstalledTooling(juggRootDir: File, toolingReleaseBuildId: String) {
        val bootstrapJar = juggRootDir.resolve("standalone/bootstrap/$toolingReleaseBuildId/standalone-bootstrap.jar")
        bootstrapJar.parentFile.mkdirs()
        bootstrapJar.writeText("bootstrap")
        val binDir = juggRootDir.resolve("standalone/bin").apply { mkdirs() }
        binDir.resolve("jugg-standalone").writeText("#!/bin/sh\n")
        binDir.resolve("jugg-standalone.bat").writeText("@echo off\r\n")
    }

    private fun downloadServer(files: Map<String, ByteArray>): JuggServer {
        return mock {
            on { downloadFile(any(), any()) } doAnswer { invocation ->
                val url = invocation.getArgument<String>(0)
                val target = invocation.getArgument<File>(1)
                target.parentFile?.mkdirs()
                target.writeBytes(files.getValue(url))
                Unit
            }
        }
    }

    @Test
    fun `resolveBundle uses embedded bundle without network call when present`() {
        val workDir = Files.createTempDirectory("jugg-resolve-embedded").toFile()
        try {
            val pluginDir = workDir.resolve("plugin").apply { mkdirs() }
            val embedded = pluginDir.resolve("standalone/jugg-standalone-4.0.9-release.zip").apply {
                parentFile.mkdirs()
                writeZipBundle("4.0.9-release", "build-409")
            }
            var downloaded = false

            val location = StandaloneBundleInstallService.resolveBundle(
                pluginPath = pluginDir,
                pluginVersion = "4.0.9-release",
                serverUrl = "http://server.local:12305",
                cacheDir = workDir.resolve("cache"),
                bundleDownloader = { _, _ ->
                    downloaded = true
                    null
                },
            )

            assertEquals(embedded, location.bundle)
            assertEquals(pluginDir.resolve("lib"), location.pluginLibDir)
            assertFalse(downloaded)
        } finally {
            workDir.deleteRecursively()
        }
    }

    @Test
    fun `resolveBundle downloads and caches fallback bundle when embedded bundle is missing`() {
        val workDir = Files.createTempDirectory("jugg-resolve-fallback").toFile()
        try {
            val pluginDir = workDir.resolve("plugin").apply { mkdirs() }
            val cacheDir = workDir.resolve("cache").apply { mkdirs() }
            val staleBundle = cacheDir.resolve("jugg-standalone-4.0.7-release.zip").apply {
                writeZipBundle("4.0.7-release", "build-407")
            }
            val remoteZip = workDir.resolve("remote.zip").apply {
                writeZipBundle("4.0.9-release", "build-409")
            }
            val remoteBytes = remoteZip.readBytes()
            val requestedUrls = mutableListOf<String>()

            val first = StandaloneBundleInstallService.resolveBundle(
                pluginPath = pluginDir,
                pluginVersion = "4.0.9-release",
                serverUrl = "http://server.local:12305/",
                cacheDir = cacheDir,
                bundleDownloader = { url, target ->
                    requestedUrls.add(url)
                    target.writeBytes(remoteBytes)
                    remoteBytes.md5()
                },
            )

            assertEquals(
                listOf("http://server.local:12305/download_hot_update?version=4.0.9-release&fileKey=standalone/bundle"),
                requestedUrls,
            )
            assertEquals(cacheDir.resolve("jugg-standalone-4.0.9-release.zip"), first.bundle)
            assertTrue(first.bundle.isFile)
            assertFalse(staleBundle.exists())

            // 第二次命中本地缓存，不再请求网络
            val second = StandaloneBundleInstallService.resolveBundle(
                pluginPath = pluginDir,
                pluginVersion = "4.0.9-release",
                serverUrl = "http://server.local:12305/",
                cacheDir = cacheDir,
                bundleDownloader = { _, _ -> error("Should reuse cached fallback bundle") },
            )
            assertEquals(first.bundle, second.bundle)
        } finally {
            workDir.deleteRecursively()
        }
    }

    @Test
    fun `resolveBundle rejects mismatched md5 or version and fails cleanly without server`() {
        val workDir = Files.createTempDirectory("jugg-resolve-fallback-error").toFile()
        try {
            val pluginDir = workDir.resolve("plugin").apply { mkdirs() }
            val cacheDir = workDir.resolve("cache")
            val validZipBytes = workDir.resolve("valid.zip").apply {
                writeZipBundle("4.0.9-release", "build-409")
            }.readBytes()
            val wrongVersionZipBytes = workDir.resolve("wrong.zip").apply {
                writeZipBundle("4.0.8-release", "build-408")
            }.readBytes()

            val noServerErr = runCatching {
                StandaloneBundleInstallService.resolveBundle(
                    pluginPath = pluginDir,
                    pluginVersion = "4.0.9-release",
                    serverUrl = null,
                    cacheDir = cacheDir,
                )
            }.exceptionOrNull()
            assertContains(noServerErr?.message.orEmpty(), "Jugg standalone Bundle is missing")

            val md5Err = runCatching {
                StandaloneBundleInstallService.resolveBundle(
                    pluginPath = pluginDir,
                    pluginVersion = "4.0.9-release",
                    serverUrl = "http://server.local:12305",
                    cacheDir = cacheDir,
                    bundleDownloader = { _, target ->
                        target.writeBytes(validZipBytes)
                        "00000000000000000000000000000000"
                    },
                )
            }.exceptionOrNull()
            assertContains(md5Err?.message.orEmpty(), "MD5 check failed")
            assertFalse(cacheDir.resolve("jugg-standalone-4.0.9-release.zip").exists())

            val versionErr = runCatching {
                StandaloneBundleInstallService.resolveBundle(
                    pluginPath = pluginDir,
                    pluginVersion = "4.0.9-release",
                    serverUrl = "http://server.local:12305",
                    cacheDir = cacheDir,
                    bundleDownloader = { _, target ->
                        target.writeBytes(wrongVersionZipBytes)
                        wrongVersionZipBytes.md5()
                    },
                )
            }.exceptionOrNull()
            assertContains(versionErr?.message.orEmpty(), "version mismatch")
            assertFalse(cacheDir.resolve("jugg-standalone-4.0.9-release.zip").exists())
        } finally {
            workDir.deleteRecursively()
        }
    }

    private fun File.writeZipBundle(targetVersion: String, releaseBuildId: String) {
        parentFile?.mkdirs()
        ZipOutputStream(outputStream()).use { zip ->
            zip.writeEntry(
                "standalone_bundle_manifest.json",
                Gson().toJson(manifest(releaseBuildId, releaseBuildId, "external", targetVersion)).toByteArray(Charsets.UTF_8),
            )
        }
    }

    private fun ByteArray.md5(): String =
        MessageDigest.getInstance("MD5").digest(this).joinToString("") { "%02x".format(it) }
    private fun manifest(
        releaseBuildId: String,
        toolingReleaseBuildId: String,
        managedBy: String,
        targetVersion: String = "4.0.0-SNAPSHOT",
    ) =
        StandaloneHotUpdateManifest(
            schemaVersion = 1,
            runtimeApiVersion = 1,
            bootstrapApiVersion = 1,
            targetVersion = targetVersion,
            releaseBuildId = releaseBuildId,
            releaseChannel = "snapshot",
            toolingReleaseBuildId = toolingReleaseBuildId,
            managedBy = managedBy,
            jarFileNames = listOf("main.jar"),
            jarSha256 = mapOf("main.jar" to "sha256"),
        )

    /**
     * Simulates IntelliJ / Android Studio's PathClassLoader whose parent is PlatformClassLoader rather than
     * AppClassLoader, causing ToolProvider.getSystemJavaCompiler() to return null even on a complete JDK.
     */
    class PlatformParentSystemClassLoader(
        private val appDelegate: ClassLoader,
    ) : ClassLoader(getPlatformClassLoader()) {
        override fun findClass(name: String): Class<*> = appDelegate.loadClass(name)

        override fun findResource(name: String): URL? = appDelegate.getResource(name)

        override fun findResources(name: String): Enumeration<URL> = appDelegate.getResources(name)
    }

    companion object {
        private const val RECORD_FILE_ENV = "JUGG_TEST_RECORD_FILE"

        @JvmStatic
        fun main(args: Array<String>) {
            if (ClassLoader.getSystemClassLoader().javaClass == PlatformParentSystemClassLoader::class.java) {
                check(ToolProvider.getSystemJavaCompiler() == null) {
                    "Expected custom system class loader to hide ToolProvider.getSystemJavaCompiler()"
                }
            }
            args.getOrNull(2)?.let {
                // Warm up JDK system module image / Gson before pointing java.home at a synthetic JRE directory.
                Gson()
                System.setProperty("java.home", it)
            }
            StandaloneBundleInstallService.install(File(args[0]), File(args[1]))
        }
    }
}
