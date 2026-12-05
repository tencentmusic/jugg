package com.sickworm.intellij.jugg.server

import com.google.gson.Gson
import com.sickworm.intellij.jugg.ide.logic.StandaloneEmbeddedBundle
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class IdeaHotUpdateCoordinatorTest {

    @Test
    fun `compatible hot update preserves and re-deltas existing embedded standalone bundle when shared jars change`() {
        val root = Files.createTempDirectory("jugg-hot-update-preserve-bundle").toFile()
        val sharedChangedRuntime = "shared-runtime-v1".toByteArray()
        val sharedUnchangedRuntime = "shared-runtime-unchanged".toByteArray()
        val newlySharedRuntime = "newly-shared-runtime".toByteArray()
        val standaloneOnlyRuntime = "standalone-only-runtime".toByteArray()
        val sharedChangedBootstrap = "shared-bootstrap-v1".toByteArray()
        val sharedUnchangedBootstrap = "shared-bootstrap-unchanged".toByteArray()
        val installScript = "#!/bin/sh\necho ok\n".toByteArray()

        val oldPluginDir = root.resolve("old-plugin/jugg").apply { mkdirs() }
        val oldLibDir = oldPluginDir.resolve("lib").apply { mkdirs() }
        oldLibDir.resolve("main-4.0.0.jar").writeBytes(sharedChangedRuntime)
        oldLibDir.resolve("shared-unchanged.jar").writeBytes(sharedUnchangedRuntime)
        oldLibDir.resolve("bootstrap-4.0.0.jar").writeBytes(sharedChangedBootstrap)
        oldLibDir.resolve("bootstrap-unchanged.jar").writeBytes(sharedUnchangedBootstrap)

        val fullBundle = createBundle(
            target = root.resolve("full-4.0.0.zip"),
            targetVersion = "4.0.0",
            releaseBuildId = "build-4.0.0",
            runtimeJars = mapOf(
                contentAddressedName("shared-changed", sharedChangedRuntime) to sharedChangedRuntime,
                contentAddressedName("shared-unchanged", sharedUnchangedRuntime) to sharedUnchangedRuntime,
                contentAddressedName("newly-shared", newlySharedRuntime) to newlySharedRuntime,
                contentAddressedName("standalone-only", standaloneOnlyRuntime) to standaloneOnlyRuntime,
            ),
            bootstrapJars = mapOf(
                "changed-bootstrap.jar" to sharedChangedBootstrap,
                "unchanged-bootstrap.jar" to sharedUnchangedBootstrap,
            ),
            installScript = installScript,
        )
        val existingDeltaBundle = oldPluginDir.resolve("standalone/jugg-standalone-4.0.0.zip")
        StandaloneEmbeddedBundle.createDeltaBundle(fullBundle, oldLibDir, existingDeltaBundle)

        val newJarsDir = root.resolve("new-jars").apply { mkdirs() }
        val updatedJars = listOf(
            newJarsDir.resolve("main-4.0.1.jar").apply { writeBytes("shared-runtime-v2".toByteArray()) },
            newJarsDir.resolve("shared-unchanged.jar").apply { writeBytes(sharedUnchangedRuntime) },
            newJarsDir.resolve("bootstrap-4.0.1.jar").apply { writeBytes("shared-bootstrap-v2".toByteArray()) },
            newJarsDir.resolve("bootstrap-unchanged.jar").apply { writeBytes(sharedUnchangedBootstrap) },
            newJarsDir.resolve("newly-shared.jar").apply { writeBytes(newlySharedRuntime) },
        )
        val outputDir = root.resolve("output").apply { mkdirs() }
        val pluginZip = outputDir.resolve("jugg_plugin_update.zip")

        IdeaHotUpdateCoordinator.buildPluginInstallZip(
            updateResult = JuggHotUpdateResult(
                previousVersion = "4.0.0",
                jarFiles = updatedJars,
                standaloneBundleCandidate = null,
            ),
            targetVersion = "4.0.1",
            existingPluginPath = oldPluginDir.toPath(),
            targetZip = pluginZip,
        )

        val restartedRoot = root.resolve("restarted")
        extract(pluginZip, restartedRoot)
        val restartedPluginDir = restartedRoot.resolve("jugg")
        val preservedBundles = restartedPluginDir.resolve("standalone").listFiles().orEmpty()
            .filter { it.isFile && it.name.startsWith("jugg-standalone-") && it.extension == "zip" }
        assertEquals(listOf("jugg-standalone-4.0.0.zip"), preservedBundles.map(File::getName))

        val preservedBundle = preservedBundles.single()
        ZipFile(preservedBundle).use { zip ->
            assertNotNull(zip.getEntry("jars/${contentAddressedName("shared-changed", sharedChangedRuntime)}"))
            assertNotNull(zip.getEntry("bootstrap/changed-bootstrap.jar"))
            assertNull(zip.getEntry("jars/${contentAddressedName("shared-unchanged", sharedUnchangedRuntime)}"))
            assertNull(zip.getEntry("bootstrap/unchanged-bootstrap.jar"))
            assertNull(zip.getEntry("jars/${contentAddressedName("newly-shared", newlySharedRuntime)}"))
            assertNotNull(zip.getEntry("jars/${contentAddressedName("standalone-only", standaloneOnlyRuntime)}"))
            assertNotNull(zip.getEntry("install.sh"))
        }

        val installStageDir = root.resolve("install-stage")
        extract(preservedBundle, installStageDir)
        StandaloneEmbeddedBundle.restoreSharedJars(installStageDir, restartedPluginDir.resolve("lib"))

        assertContentEquals(
            sharedChangedRuntime,
            installStageDir.resolve("jars/${contentAddressedName("shared-changed", sharedChangedRuntime)}").readBytes(),
        )
        assertContentEquals(
            sharedUnchangedRuntime,
            installStageDir.resolve("jars/${contentAddressedName("shared-unchanged", sharedUnchangedRuntime)}").readBytes(),
        )
        assertContentEquals(
            newlySharedRuntime,
            installStageDir.resolve("jars/${contentAddressedName("newly-shared", newlySharedRuntime)}").readBytes(),
        )
        assertContentEquals(
            standaloneOnlyRuntime,
            installStageDir.resolve("jars/${contentAddressedName("standalone-only", standaloneOnlyRuntime)}").readBytes(),
        )
        assertContentEquals(
            sharedChangedBootstrap,
            installStageDir.resolve("bootstrap/changed-bootstrap.jar").readBytes(),
        )
        assertContentEquals(
            sharedUnchangedBootstrap,
            installStageDir.resolve("bootstrap/unchanged-bootstrap.jar").readBytes(),
        )
        assertContentEquals(installScript, installStageDir.resolve("install.sh").readBytes())
        assertTrue(outputDir.listFiles().orEmpty().none { it.name.startsWith(".standalone-") })
    }

    @Test
    fun `consecutive compatible hot updates keep embedded standalone bundle restorable`() {
        val root = Files.createTempDirectory("jugg-hot-update-consecutive").toFile()
        val runtimeA = "runtime-a-v1".toByteArray()
        val runtimeB = "runtime-b-v1".toByteArray()
        val bootstrapA = "bootstrap-a-v1".toByteArray()

        val pluginV1 = root.resolve("plugin-v1/jugg").apply { mkdirs() }
        val libV1 = pluginV1.resolve("lib").apply { mkdirs() }
        libV1.resolve("a.jar").writeBytes(runtimeA)
        libV1.resolve("b.jar").writeBytes(runtimeB)
        libV1.resolve("boot.jar").writeBytes(bootstrapA)

        val fullBundle = createBundle(
            target = root.resolve("full-4.0.0.zip"),
            targetVersion = "4.0.0",
            releaseBuildId = "build-4.0.0",
            runtimeJars = mapOf(
                contentAddressedName("a", runtimeA) to runtimeA,
                contentAddressedName("b", runtimeB) to runtimeB,
            ),
            bootstrapJars = mapOf("boot.jar" to bootstrapA),
        )
        StandaloneEmbeddedBundle.createDeltaBundle(fullBundle, libV1, pluginV1.resolve("standalone/jugg-standalone-4.0.0.zip"))

        val jarsV2Dir = root.resolve("jars-v2").apply { mkdirs() }
        val jarsV2 = listOf(
            jarsV2Dir.resolve("a.jar").apply { writeBytes("runtime-a-v2".toByteArray()) },
            jarsV2Dir.resolve("b.jar").apply { writeBytes(runtimeB) },
            jarsV2Dir.resolve("boot.jar").apply { writeBytes(bootstrapA) },
        )
        val zipV2 = root.resolve("update-v2.zip")
        IdeaHotUpdateCoordinator.buildPluginInstallZip(
            updateResult = JuggHotUpdateResult("4.0.0", jarsV2, standaloneBundleCandidate = null),
            targetVersion = "4.0.1",
            existingPluginPath = pluginV1.toPath(),
            targetZip = zipV2,
        )
        val pluginV2Root = root.resolve("plugin-v2")
        extract(zipV2, pluginV2Root)
        val pluginV2 = pluginV2Root.resolve("jugg")

        val jarsV3Dir = root.resolve("jars-v3").apply { mkdirs() }
        val jarsV3 = listOf(
            jarsV3Dir.resolve("a.jar").apply { writeBytes("runtime-a-v3".toByteArray()) },
            jarsV3Dir.resolve("b.jar").apply { writeBytes("runtime-b-v3".toByteArray()) },
            jarsV3Dir.resolve("boot.jar").apply { writeBytes("bootstrap-a-v3".toByteArray()) },
        )
        val zipV3 = root.resolve("update-v3.zip")
        IdeaHotUpdateCoordinator.buildPluginInstallZip(
            updateResult = JuggHotUpdateResult("4.0.1", jarsV3, standaloneBundleCandidate = null),
            targetVersion = "4.0.2",
            existingPluginPath = pluginV2.toPath(),
            targetZip = zipV3,
        )
        val pluginV3Root = root.resolve("plugin-v3")
        extract(zipV3, pluginV3Root)
        val pluginV3 = pluginV3Root.resolve("jugg")
        val bundleV3 = pluginV3.resolve("standalone/jugg-standalone-4.0.0.zip")
        assertTrue(bundleV3.isFile)

        val stageDir = root.resolve("stage-v3")
        extract(bundleV3, stageDir)
        StandaloneEmbeddedBundle.restoreSharedJars(stageDir, pluginV3.resolve("lib"))

        assertContentEquals(runtimeA, stageDir.resolve("jars/${contentAddressedName("a", runtimeA)}").readBytes())
        assertContentEquals(runtimeB, stageDir.resolve("jars/${contentAddressedName("b", runtimeB)}").readBytes())
        assertContentEquals(bootstrapA, stageDir.resolve("bootstrap/boot.jar").readBytes())
    }

    @Test
    fun `reinstall update with standalone bundle candidate replaces existing embedded bundle`() {
        val root = Files.createTempDirectory("jugg-hot-update-reinstall-bundle").toFile()
        val oldShared = "old-shared".toByteArray()
        val newShared = "new-shared".toByteArray()
        val newStandaloneOnly = "new-standalone-only".toByteArray()
        val newBootstrap = "new-bootstrap".toByteArray()

        val oldPluginDir = root.resolve("old-plugin/jugg").apply { mkdirs() }
        val oldLibDir = oldPluginDir.resolve("lib").apply { mkdirs() }
        oldLibDir.resolve("shared.jar").writeBytes(oldShared)
        val oldBundle = createBundle(
            target = root.resolve("old-full.zip"),
            targetVersion = "4.0.0",
            releaseBuildId = "build-4.0.0",
            runtimeJars = mapOf(contentAddressedName("old", oldShared) to oldShared),
            bootstrapJars = emptyMap(),
        )
        StandaloneEmbeddedBundle.createDeltaBundle(oldBundle, oldLibDir, oldPluginDir.resolve("standalone/jugg-standalone-4.0.0.zip"))

        val candidateBundle = createBundle(
            target = root.resolve("candidate-4.1.0.zip"),
            targetVersion = "4.1.0",
            releaseBuildId = "build-4.1.0",
            runtimeJars = mapOf(
                contentAddressedName("new-shared", newShared) to newShared,
                contentAddressedName("new-only", newStandaloneOnly) to newStandaloneOnly,
            ),
            bootstrapJars = mapOf("new-bootstrap.jar" to newBootstrap),
        )
        val newJarsDir = root.resolve("new-jars").apply { mkdirs() }
        val newJars = listOf(
            newJarsDir.resolve("shared.jar").apply { writeBytes(newShared) },
        )
        val pluginZip = root.resolve("reinstall.zip")

        IdeaHotUpdateCoordinator.buildPluginInstallZip(
            updateResult = JuggHotUpdateResult("4.0.0", newJars, standaloneBundleCandidate = candidateBundle),
            targetVersion = "4.1.0",
            existingPluginPath = oldPluginDir.toPath(),
            targetZip = pluginZip,
        )

        val restartedRoot = root.resolve("restarted")
        extract(pluginZip, restartedRoot)
        val restartedPluginDir = restartedRoot.resolve("jugg")
        val bundles = restartedPluginDir.resolve("standalone").listFiles().orEmpty().map(File::getName)
        assertEquals(listOf("jugg-standalone-4.1.0.zip"), bundles)

        val stageDir = root.resolve("stage")
        extract(restartedPluginDir.resolve("standalone/jugg-standalone-4.1.0.zip"), stageDir)
        StandaloneEmbeddedBundle.restoreSharedJars(stageDir, restartedPluginDir.resolve("lib"))
        assertContentEquals(newShared, stageDir.resolve("jars/${contentAddressedName("new-shared", newShared)}").readBytes())
        assertContentEquals(newStandaloneOnly, stageDir.resolve("jars/${contentAddressedName("new-only", newStandaloneOnly)}").readBytes())
        assertContentEquals(newBootstrap, stageDir.resolve("bootstrap/new-bootstrap.jar").readBytes())
    }

    @Test
    fun `compatible hot update without existing standalone bundle packages plugin jars only`() {
        val root = Files.createTempDirectory("jugg-hot-update-no-existing-bundle").toFile()
        val oldPluginDir = root.resolve("old-plugin/jugg").apply { mkdirs() }
        oldPluginDir.resolve("lib").mkdirs()
        val newJar = root.resolve("new-jars/main.jar").apply {
            parentFile.mkdirs()
            writeBytes("main-v2".toByteArray())
        }
        val pluginZip = root.resolve("update.zip")

        IdeaHotUpdateCoordinator.buildPluginInstallZip(
            updateResult = JuggHotUpdateResult("3.9.0", listOf(newJar), standaloneBundleCandidate = null),
            targetVersion = "4.0.1",
            existingPluginPath = oldPluginDir.toPath(),
            targetZip = pluginZip,
        )

        ZipFile(pluginZip).use { zip ->
            assertNotNull(zip.getEntry("jugg/lib/main.jar"))
            assertTrue(zip.entries().asSequence().none { it.name.startsWith("jugg/standalone/") })
        }
    }

    @Test
    fun `compatible hot update fails instead of wiping embedded bundle when old shared jar is unavailable`() {
        val root = Files.createTempDirectory("jugg-hot-update-unrestorable").toFile()
        val sharedRuntime = "shared-runtime-v1".toByteArray()
        val oldPluginDir = root.resolve("old-plugin/jugg").apply { mkdirs() }
        val oldLibDir = oldPluginDir.resolve("lib").apply { mkdirs() }
        val oldSharedJar = oldLibDir.resolve("main-4.0.0.jar").apply { writeBytes(sharedRuntime) }

        val fullBundle = createBundle(
            target = root.resolve("full-4.0.0.zip"),
            targetVersion = "4.0.0",
            releaseBuildId = "build-4.0.0",
            runtimeJars = mapOf(contentAddressedName("shared", sharedRuntime) to sharedRuntime),
            bootstrapJars = emptyMap(),
        )
        StandaloneEmbeddedBundle.createDeltaBundle(
            fullBundle,
            oldLibDir,
            oldPluginDir.resolve("standalone/jugg-standalone-4.0.0.zip"),
        )
        assertTrue(oldSharedJar.delete())

        val newJar = root.resolve("new-jars/main-4.0.1.jar").apply {
            parentFile.mkdirs()
            writeBytes("shared-runtime-v2".toByteArray())
        }
        val outputDir = root.resolve("output").apply { mkdirs() }
        val pluginZip = outputDir.resolve("jugg_plugin_update.zip")

        assertFailsWith<IllegalStateException> {
            IdeaHotUpdateCoordinator.buildPluginInstallZip(
                updateResult = JuggHotUpdateResult("4.0.0", listOf(newJar), standaloneBundleCandidate = null),
                targetVersion = "4.0.1",
                existingPluginPath = oldPluginDir.toPath(),
                targetZip = pluginZip,
            )
        }

        assertFalse(pluginZip.exists())
        assertTrue(outputDir.listFiles().orEmpty().none { it.name.startsWith(".standalone-") })
    }

    private fun createBundle(
        target: File,
        targetVersion: String,
        releaseBuildId: String,
        runtimeJars: Map<String, ByteArray>,
        bootstrapJars: Map<String, ByteArray>,
        installScript: ByteArray = "#!/bin/sh\n".toByteArray(),
    ): File {
        val manifest = mapOf(
            "schemaVersion" to 1,
            "runtimeApiVersion" to 1,
            "bootstrapApiVersion" to 1,
            "targetVersion" to targetVersion,
            "releaseBuildId" to releaseBuildId,
            "releaseChannel" to "stable",
            "toolingReleaseBuildId" to releaseBuildId,
            "managedBy" to "external",
            "jarFileNames" to runtimeJars.keys.toList(),
            "jarSha256" to runtimeJars.mapValues { (_, bytes) -> bytes.sha256() },
            "bootstrapFileNames" to bootstrapJars.keys.toList(),
            "bootstrapSha256" to bootstrapJars.mapValues { (_, bytes) -> bytes.sha256() },
        )
        ZipOutputStream(target.outputStream()).use { zip ->
            zip.writeEntry("standalone_bundle_manifest.json", Gson().toJson(manifest).toByteArray())
            runtimeJars.forEach { (name, bytes) -> zip.writeEntry("jars/$name", bytes) }
            bootstrapJars.forEach { (name, bytes) -> zip.writeEntry("bootstrap/$name", bytes) }
            zip.writeEntry("install.sh", installScript)
        }
        return target
    }

    private fun extract(zipFile: File, targetDir: File) {
        ZipInputStream(zipFile.inputStream()).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                val target = targetDir.resolve(entry.name)
                if (entry.isDirectory) {
                    target.mkdirs()
                } else {
                    target.parentFile.mkdirs()
                    target.outputStream().use(zip::copyTo)
                }
            }
        }
    }

    private fun ZipOutputStream.writeEntry(name: String, content: ByteArray) {
        putNextEntry(ZipEntry(name))
        write(content)
        closeEntry()
    }

    private fun contentAddressedName(prefix: String, content: ByteArray) = "$prefix-${content.sha256()}.jar"

    private fun ByteArray.sha256(): String = MessageDigest.getInstance("SHA-256")
        .digest(this).joinToString("") { "%02x".format(it) }
}
