package com.sickworm.intellij.jugg.cmdline

import org.junit.Test
import com.google.gson.JsonParser
import com.sickworm.intellij.jugg.runtime.PluginInfoReader
import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.security.MessageDigest
import java.util.jar.JarFile
import java.util.jar.Manifest
import java.util.concurrent.TimeUnit
import java.util.zip.ZipFile
import javax.tools.ToolProvider
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class CmdLineDistributionArchitectureTest {

    @Test
    fun `standalone bundle contains the complete content addressed Java 11 runtime`() {
        val distributionDir = findRepoFile("cmd_line/build/distributions")
        val bundle = distributionDir.listFiles().orEmpty().single {
            it.name.startsWith("jugg-standalone-") && it.extension == "zip"
        }
        ZipFile(bundle).use { zip ->
            listOf("install.command", "install.sh", "install.cmd", "standalone_bundle_manifest.json").forEach {
                assertNotNull(zip.getEntry(it), "Missing bundle entry: $it")
            }
            val manifest = zip.getInputStream(zip.getEntry("standalone_bundle_manifest.json")).reader().use {
                JsonParser.parseReader(it).asJsonObject
            }
            assertTrue(manifest.get("releaseBuildId").asString.isNotBlank())
            val declaredJars = manifest.getAsJsonArray("jarFileNames").map { it.asString }
            val actualJars = zip.entries().asSequence().map { it.name }
                .filter { it.startsWith("jars/") && it.endsWith(".jar") }.map { it.removePrefix("jars/") }.toList()
            assertEquals(declaredJars.sorted(), actualJars.sorted())
            assertTrue(declaredJars.isNotEmpty())
            assertTrue(declaredJars.all(CONTENT_ADDRESSED_JAR::matches))
            assertFalse(declaredJars.any { it.startsWith("jna-") })
            actualJars.forEach { jarName ->
                zip.getInputStream(zip.getEntry("jars/$jarName")).use { verifyJava11Classes(it, jarName) }
            }
            val bootstrapFiles = manifest.getAsJsonArray("bootstrapFileNames").map { it.asString }
            assertTrue(bootstrapFiles.contains("standalone-bootstrap.jar"))
            bootstrapFiles.forEach { fileName ->
                val entry = assertNotNull(zip.getEntry("bootstrap/$fileName"), "Missing bootstrap file: $fileName")
                zip.getInputStream(entry).use { verifyJava11Classes(it, fileName) }
            }
            assertNotNull(zip.getEntry("cli/jugg.py"))
            assertNotNull(zip.getEntry("cli/py/cmd/cmd_stop.py"))
            assertNotNull(zip.getEntry("cli/py/cmd/cmd_install_skills.py"))
            val mainJarEntry = zip.entries().asSequence().single {
                it.name.startsWith("jars/main-") && it.name.endsWith(".jar")
            }
            val hasBundledSkillsZip = zip.getInputStream(mainJarEntry).use { mainJarStream ->
                java.util.zip.ZipInputStream(mainJarStream).use { inner ->
                    generateSequence { inner.nextEntry }.any { it.name == "docs/skills/docs-skills.zip" }
                }
            }
            assertTrue(hasBundledSkillsZip, "Standalone main JAR must bundle docs/skills/docs-skills.zip")
            val installSh = zip.readText("install.sh")
            val installCmd = zip.readText("install.cmd")
            val posixCli = zip.readText("cli/jugg")
            val windowsCli = zip.readText("cli/jugg.cmd")
            assertTrue(installSh.contains("JAVA_HOME"))
            assertTrue(installSh.contains("command -v java"))
            assertTrue(installCmd.contains("%JAVA_HOME%\\bin\\java.exe"))
            assertTrue(installCmd.contains("where java"))
            assertTrue(installCmd.contains("StandaloneBundleInstallerMain \"%~dp0.\" %*"))
            assertTrue(posixCli.contains("sys.version_info < (3, 7)"))
            assertTrue(windowsCli.contains("sys.version_info >= (3, 7)"))
        }
    }

    @Test
    fun `standalone bundle and runtime metadata preserve version and release channel`() {
        val distributionDir = findRepoFile("cmd_line/build/distributions")
        val bundle = distributionDir.listFiles().orEmpty().single {
            it.name.startsWith("jugg-standalone-") && it.extension == "zip"
        }
        ZipFile(bundle).use { zip ->
            val manifest = zip.getInputStream(zip.getEntry("standalone_bundle_manifest.json")).reader().use {
                JsonParser.parseReader(it).asJsonObject
            }
            val targetVersion = manifest.get("targetVersion").asString
            val releaseChannel = manifest.get("releaseChannel").asString
            assertTrue(targetVersion.isNotBlank(), "targetVersion must not be blank")
            assertEquals("jugg-standalone-$targetVersion.zip", bundle.name)
            assertEquals(targetVersion, PluginInfoReader.getPluginVersion())

            val cmdLineJarEntry = zip.entries().asSequence().single {
                it.name.startsWith("jars/cmd_line-") && it.name.endsWith(".jar")
            }
            val packagedRuntimeVersion = zip.getInputStream(cmdLineJarEntry).use { readPackagedRuntimeVersion(it) }
            assertEquals(targetVersion, packagedRuntimeVersion)

            val explicitPluginVersion = System.getProperty("jugg.test.explicitPluginVersion")
            if (!explicitPluginVersion.isNullOrBlank()) {
                assertEquals(explicitPluginVersion, targetVersion)
            }
            assertEquals(expectedReleaseChannel(targetVersion), releaseChannel)
        }
    }

    @Test
    fun `distribution has one owner for each Android runtime class`() {
        val jars = findRepoFile("cmd_line/build/install/cmd_line/lib").listFiles()
            .orEmpty().filter { it.extension == "jar" }
        val expectedOwners = mapOf(
            "com/android/ddmlib/IDevice.class" to "ddmlib-",
            "com/android/ddmlib/IShellEnabledDevice.class" to "ddmlib-",
            "com/android/tools/deployer/model/Apk.class" to "standalone_deployer-",
            "com/android/tools/deployer/model/ApkEntry.class" to "standalone_deployer-",
            "com/android/tools/deployer/model/DexClass.class" to "standalone_deployer-",
            "com/android/tools/idea/protobuf/ByteString.class" to "studio-proto.jar",
        )

        expectedOwners.forEach { (className, expectedOwner) ->
            val owners = jars.filter { jar -> JarFile(jar).use { it.getJarEntry(className) != null } }
            assertEquals(1, owners.size, "$className owners: ${owners.map(File::getName)}")
            assertTrue(owners.single().name.startsWith(expectedOwner), "$className owner: ${owners.single().name}")
        }

        val baseApi = jars.single { it.name == "base_api.jar" }
        JarFile(baseApi).use { jar ->
            assertFalse(jar.entries().asSequence().any { it.name.startsWith("com/android/") })
        }
    }

    @Test
    fun `content addressed runtime prepares packaged deployer resources`() {
        val runtimeJars = findRepoFile("cmd_line/build/standalone-bundle/jars").listFiles()
            .orEmpty().filter { it.extension == "jar" }
        val root = Files.createTempDirectory("jugg-standalone-protocol").toFile()
        val source = root.resolve("src/ProtocolDependencyProbe.java")
        val classes = root.resolve("classes").apply { mkdirs() }
        source.parentFile.mkdirs()
        source.writeText("""
            public final class ProtocolDependencyProbe {
                public static void main(String[] args) throws Exception {
                    Class<?> type = Class.forName("com.sickworm.intellij.jugg.deploy.run.StandaloneDeployerResources");
                    Object instance = type.getField("INSTANCE").get(null);
                    type.getMethod("prepare").invoke(instance);
                }
            }
        """.trimIndent())
        val compiler = checkNotNull(ToolProvider.getSystemJavaCompiler())
        assertEquals(0, compiler.run(null, null, null, "-d", classes.path, source.path))
        val classpath = (listOf(classes) + runtimeJars).joinToString(File.pathSeparator) { it.path }
        val java = File(System.getProperty("java.home"), "bin/java")

        val process = ProcessBuilder(
            java.path,
            "-Djugg.root.dir=${root.resolve("home").path}",
            "-cp",
            classpath,
            "ProtocolDependencyProbe",
        ).redirectErrorStream(true).start()
        assertTrue(process.waitFor(30, TimeUnit.SECONDS), "Protocol dependency probe timed out")
        val output = process.inputStream.bufferedReader().use { it.readText() }

        assertEquals(0, process.exitValue(), output)
    }

    @Test
    fun `standalone bundle third party jars and compliance inventory stay in sync`() {
        val distributionDir = findRepoFile("cmd_line/build/distributions")
        val bundle = distributionDir.listFiles().orEmpty().single {
            it.name.startsWith("jugg-standalone-") && it.extension == "zip"
        }
        val declaredJars = ZipFile(bundle).use { zip ->
            val manifest = zip.getInputStream(zip.getEntry("standalone_bundle_manifest.json")).reader().use {
                JsonParser.parseReader(it).asJsonObject
            }
            val runtimeJars = manifest.getAsJsonArray("jarFileNames").map {
                stripContentAddressHash(it.asString)
            }
            val bootstrapJars = manifest.getAsJsonArray("bootstrapFileNames").map { it.asString }
            (runtimeJars + bootstrapJars).distinct().sorted()
        }

        val componentsText = findRepoFile("third_party/components.csv").readText()
        val normalizedComponentsText = componentsText.replace("\r\n", "\n")
        val csvRows = parseCsv(normalizedComponentsText)
        assertTrue(csvRows.size >= 108, "Expected at least 108 compliance inventory rows, found ${csvRows.size}")

        val thirdPartyJars = declaredJars.filterNot(::isJuggOwnedJar)
        val unmappedJars = thirdPartyJars.filterNot { jarName -> isCoveredByInventory(jarName, csvRows) }
        assertTrue(
            unmappedJars.isEmpty(),
            "Standalone bundle third-party JARs missing from third_party/components.csv: $unmappedJars"
        )

        val standaloneDeployerJar = declaredJars.find { it.startsWith("standalone_deployer-") && it.endsWith(".jar") }
        assertNotNull(standaloneDeployerJar, "Expected standalone_deployer JAR in standalone bundle")
        val modifiedDeployerRow = csvRows.find { row ->
            row["modified"] == "Yes" &&
                row["notes"].orEmpty().contains("standalone_deployer", ignoreCase = true) &&
                row["notes"].orEmpty().contains("Quail", ignoreCase = true)
        }
        assertNotNull(
            modifiedDeployerRow,
            "Expected a modified=Yes entry for reconstructed Android Studio Quail deployer source in components.csv"
        )
        val nativeInstallerRow = csvRows.find { row ->
            row["notes"].orEmpty().contains("arm64-v8a") &&
                row["notes"].orEmpty().contains("x86_64") &&
                row["notes"].orEmpty().contains("installer", ignoreCase = true)
        }
        assertNotNull(
            nativeInstallerRow,
            "Expected an entry for the 4 ABI prebuilt Android native installer binaries in components.csv"
        )

        val modificationsDoc = findRepoFile("third_party/MODIFICATIONS.md").readText()
        val expectedModifiedHeading = "## ${modifiedDeployerRow["name"]} ${modifiedDeployerRow["version"]}"
        assertTrue(
            modificationsDoc.contains(expectedModifiedHeading),
            "Expected $expectedModifiedHeading in third_party/MODIFICATIONS.md"
        )

        val r8AndStandaloneJars = listOf(
            "kxml2-2.3.0.jar",
            "commons-logging-1.2.jar",
            "httpclient-4.5.6.jar",
            "httpmime-4.5.6.jar",
        )
        r8AndStandaloneJars.forEach { jarName ->
            val row = findCoveringRow(jarName, csvRows)
            assertNotNull(row, "Expected inventory row for $jarName")
            assertTrue(
                row["notes"].orEmpty().contains("standalone", ignoreCase = true),
                "Expected notes for $jarName (${row["name"]} ${row["version"]}) to document standalone JAR distribution"
            )
        }

        val kotlinJdomRow = csvRows.single {
            it["download_url"]?.endsWith("/org/jetbrains/intellij/deps/jdom/2.0.6/jdom-2.0.6.jar") == true
        }
        assertFalse(
            kotlinJdomRow["notes"].orEmpty().contains("Jetifier Processor"),
            "Row 94 (Kotlin-embedded JDOM 2.0.6) notes must not refer to Jetifier Processor: ${kotlinJdomRow["notes"]}"
        )

        val sbom = JsonParser.parseString(
            findRepoFile("third_party/sbom/jugg-third-party.spdx.json").readText()
        ).asJsonObject
        assertEquals(
            csvRows.size,
            sbom.getAsJsonArray("packages").size(),
            "SPDX SBOM package count must match third_party/components.csv row count"
        )
        val expectedNamespace = "https://tencentmusic.github.io/jugg/?spdx=third-party-components-" +
            sha256Hex(normalizedComponentsText.toByteArray(Charsets.UTF_8))
        val crlfNormalizedNamespace = "https://tencentmusic.github.io/jugg/?spdx=third-party-components-" +
            sha256Hex(normalizedComponentsText.replace("\n", "\r\n").replace("\r\n", "\n").toByteArray(Charsets.UTF_8))
        assertEquals(
            expectedNamespace,
            sbom.get("documentNamespace").asString,
            "SPDX SBOM documentNamespace must match LF-normalized SHA-256 of third_party/components.csv"
        )
        assertEquals(expectedNamespace, crlfNormalizedNamespace)

        val integrationDoc = findRepoFile("third_party/INTEGRATION.md").readText()
        assertTrue(
            integrationDoc.contains("jugg/standalone/"),
            "third_party/INTEGRATION.md must include jugg/standalone/ in the plugin distribution boundary"
        )
    }

    private fun stripContentAddressHash(jarName: String): String {
        return CONTENT_ADDRESSED_SUFFIX.replace(jarName, ".jar")
    }

    private fun isJuggOwnedJar(jarName: String): Boolean {
        return JUGG_OWNED_JAR_PATTERNS.any { it.matches(jarName) }
    }

    private fun isCoveredByInventory(jarName: String, rows: List<Map<String, String>>): Boolean {
        return findCoveringRow(jarName, rows) != null
    }

    private fun findCoveringRow(jarName: String, rows: List<Map<String, String>>): Map<String, String>? {
        val activeRows = rows.filterNot { it["notes"].orEmpty().startsWith("Not distributed", ignoreCase = true) }
        val directMatch = activeRows.find { row ->
            row["download_url"].orEmpty().substringAfterLast('/') == jarName
        }
        if (directMatch != null) return directMatch

        val suiteMatcher = SUITE_JAR_MATCHERS.find { it.pattern.matches(jarName) } ?: return null
        val matchResult = suiteMatcher.pattern.matchEntire(jarName) ?: return null
        val jarVersion = suiteMatcher.versionGroup?.let { matchResult.groupValues[it] }
        return activeRows.find { row ->
            row["name"] == suiteMatcher.componentName &&
                (jarVersion == null || row["version"] == jarVersion)
        }
    }

    private fun parseCsv(content: String): List<Map<String, String>> {
        val records = mutableListOf<List<String>>()
        val currentRow = mutableListOf<String>()
        val field = StringBuilder()
        var inQuotes = false
        var i = 0
        while (i < content.length) {
            val c = content[i]
            if (inQuotes) {
                if (c == '"') {
                    if (i + 1 < content.length && content[i + 1] == '"') {
                        field.append('"')
                        i++
                    } else {
                        inQuotes = false
                    }
                } else {
                    field.append(c)
                }
            } else {
                when (c) {
                    '"' -> inQuotes = true
                    ',' -> {
                        currentRow.add(field.toString())
                        field.setLength(0)
                    }
                    '\r' -> {
                        // Skip CR in CRLF.
                    }
                    '\n' -> {
                        currentRow.add(field.toString())
                        field.setLength(0)
                        if (currentRow.any { it.isNotEmpty() }) {
                            records.add(currentRow.toList())
                        }
                        currentRow.clear()
                    }
                    else -> field.append(c)
                }
            }
            i++
        }
        if (field.isNotEmpty() || currentRow.isNotEmpty()) {
            currentRow.add(field.toString())
            if (currentRow.any { it.isNotEmpty() }) {
                records.add(currentRow.toList())
            }
        }
        val headers = records.first()
        return records.drop(1).map { values ->
            assertEquals(headers.size, values.size, "Unexpected CSV column count in row: $values")
            headers.zip(values).toMap()
        }
    }

    private fun findRepoFile(path: String): File {
        var current = File("").absoluteFile
        while (true) {
            val candidate = current.resolve(path)
            if (candidate.exists()) return candidate
            current = current.parentFile ?: error("Cannot find $path")
        }
    }

    private fun verifyJava11Classes(input: InputStream, jarName: String) {
        java.util.jar.JarInputStream(input).use { jar ->
            while (true) {
                val entry = jar.nextJarEntry ?: break
                if (!entry.name.endsWith(".class") || entry.name.startsWith("META-INF/versions/")) continue
                val header = ByteArray(8)
                var offset = 0
                while (offset < header.size) {
                    val read = jar.read(header, offset, header.size - offset)
                    if (read < 0) break
                    offset += read
                }
                assertEquals(8, offset, "Invalid class header: $jarName!/${entry.name}")
                val major = (header[6].toInt() and 0xff shl 8) or (header[7].toInt() and 0xff)
                assertTrue(major <= 55, "Java $major class is not Java 11 compatible: $jarName!/${entry.name}")
            }
        }
    }

    private fun sha256Hex(bytes: ByteArray): String {
        return MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    }

    private fun ZipFile.readText(path: String): String {
        val entry = assertNotNull(getEntry(path), "Missing bundle entry: $path")
        return getInputStream(entry).reader().use { it.readText() }
    }

    private data class SuiteJarMatcher(
        val pattern: Regex,
        val componentName: String,
        val versionGroup: Int?,
    )

    private fun readPackagedRuntimeVersion(input: InputStream): String? {
        java.util.jar.JarInputStream(input).use { jar ->
            while (true) {
                val entry = jar.nextJarEntry ?: return null
                if (entry.name == "META-INF/JUGG_PLUGIN_INFO.MF") {
                    return Manifest(jar).mainAttributes.getValue("Version")
                }
            }
        }
    }

    private fun expectedReleaseChannel(version: String): String {
        return when {
            version.contains("SNAPSHOT") -> "snapshot"
            version.contains("-canary") -> "canary"
            version.contains("-dev") -> "dev"
            else -> "stable"
        }
    }
    private companion object {
        val CONTENT_ADDRESSED_JAR = Regex(".+-[0-9a-f]{64}\\.jar")
        val CONTENT_ADDRESSED_SUFFIX = Regex("-[0-9a-f]{64}\\.jar$")
        val JUGG_OWNED_JAR_PATTERNS = listOf(
            Regex("^main-[0-9a-f]+\\.jar$"),
            Regex("^aapt2-inclink-[0-9a-f]+\\.jar$"),
            Regex("^interface-[0-9a-f]+\\.jar$"),
            Regex("^cmd_line\\.jar$"),
            Regex("^base_api\\.jar$"),
            Regex("^standalone-bootstrap\\.jar$"),
            Regex("^standalone_deployer-[0-9a-f]+\\.jar$"),
        )
        val SUITE_JAR_MATCHERS = listOf(
            SuiteJarMatcher(
                Regex("^asm-(?:analysis|commons|tree|util)-(.+)\\.jar$"),
                "ASM / ASM Util / ASM Tree / ASM Analysis / ASM Commons",
                1
            ),
            SuiteJarMatcher(
                Regex("^(?:baseLibrary|databinding-common|databinding-compiler-common)-(.+)\\.jar$"),
                "Android Data Binding compiler suite",
                1
            ),
            SuiteJarMatcher(
                Regex("^dex-(?:reader-api|reader|writer)-(.+)\\.jar$"),
                "dex2jar dex-reader/dex-writer",
                1
            ),
            SuiteJarMatcher(
                Regex("^httpmime-(.+)\\.jar$"),
                "Apache HttpClient / HttpMime",
                1
            ),
            SuiteJarMatcher(
                Regex("^jugg-repackage-asm(?:-(?:commons|tree))?-(.+)\\.jar$"),
                "ASM",
                1
            ),
            SuiteJarMatcher(
                Regex("^kotlin-android-extensions-(.+)_modified\\.jar$"),
                "Kotlin Android Extensions",
                1
            ),
            SuiteJarMatcher(
                Regex("^kotlin-(?:compiler-embeddable|daemon-embeddable|reflect|script-runtime|stdlib-jdk7|stdlib-jdk8|stdlib)-(.+)\\.jar$"),
                "Kotlin compiler/runtime suite",
                1
            ),
            SuiteJarMatcher(
                Regex("^r8-(.+)\\.jar$"),
                "R8",
                1
            ),
            SuiteJarMatcher(
                Regex("^slf4j-api-(.+)\\.jar$"),
                "SLF4J API / NOP binding",
                1
            ),
            SuiteJarMatcher(
                Regex("^sqlite-jdbc-(.+)-lite\\.jar$"),
                "Xerial SQLite JDBC",
                1
            ),
            SuiteJarMatcher(
                Regex("^txw2-(.+)\\.jar$"),
                "JAXB Runtime and TXW2",
                1
            ),
            SuiteJarMatcher(
                Regex("^deploy_java_proto\\.jar$"),
                "Android Studio Deployer Protocol Definitions (deploy_java_proto)",
                null
            ),
            SuiteJarMatcher(
                Regex("^studio-proto\\.jar$"),
                "Protocol Buffers, Android Studio relocated runtime (studio-proto)",
                null
            ),
        )
    }
}
