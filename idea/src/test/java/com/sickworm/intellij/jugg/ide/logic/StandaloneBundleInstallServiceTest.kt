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
import java.nio.file.Files
import java.security.MessageDigest
import kotlin.test.Test
import kotlin.test.assertContains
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
    fun `idea managed runtime updates when embedded tooling build changes`() {
        val rootDir = Files.createTempDirectory("jugg-standalone-tooling-update").toFile()
        assertTrue(StandaloneBundleInstallService.shouldInstallRuntime(
            isCliInstalled = true,
            activeManifest = manifest("runtime-1", "tooling-1", "idea"),
            bundledReleaseBuildId = "tooling-2",
            juggRootDir = rootDir,
        ))
    }

    @Test
    fun `missing idea runtime is installed when cli already exists`() {
        val rootDir = Files.createTempDirectory("jugg-standalone-missing-runtime").toFile()
        assertTrue(StandaloneBundleInstallService.shouldInstallRuntime(
            isCliInstalled = true,
            activeManifest = null,
            bundledReleaseBuildId = "tooling-1",
            juggRootDir = rootDir,
        ))
    }

    @Test
    fun `runtime is not installed before cli setup`() {
        val rootDir = Files.createTempDirectory("jugg-standalone-no-cli").toFile()
        assertFalse(StandaloneBundleInstallService.shouldInstallRuntime(
            isCliInstalled = false,
            activeManifest = null,
            bundledReleaseBuildId = "tooling-1",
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
            bundledReleaseBuildId = "tooling-1",
            juggRootDir = rootDir,
        ))
    }

    @Test
    fun `idea managed runtime reinstalls when declared tooling is missing on disk`() {
        val rootDir = Files.createTempDirectory("jugg-standalone-missing-tooling").toFile()
        assertTrue(StandaloneBundleInstallService.shouldInstallRuntime(
            isCliInstalled = true,
            activeManifest = manifest("hot-update-2", "tooling-1", "idea"),
            bundledReleaseBuildId = "tooling-1",
            juggRootDir = rootDir,
        ))
    }

    @Test
    fun `external runtime is not replaced automatically`() {
        val rootDir = Files.createTempDirectory("jugg-standalone-external").toFile()
        assertFalse(StandaloneBundleInstallService.shouldInstallRuntime(
            isCliInstalled = true,
            activeManifest = manifest("runtime-2", "tooling-2", "external"),
            bundledReleaseBuildId = "tooling-1",
            juggRootDir = rootDir,
        ))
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
            bundledReleaseBuildId = "tooling-1",
            juggRootDir = rootDir,
        ))
    }

    @Test
    fun `hot update does not convert external standalone runtime to idea managed`() {
        val rootDir = Files.createTempDirectory("jugg-standalone-external-hot-update").toFile()
        val idea = "idea".toByteArray()
        val standalone = "standalone".toByteArray()
        val server = downloadServer(mapOf(
            "https://server/idea.jar" to idea,
            "https://server/standalone.jar" to standalone,
        ))
        val manager = JuggHotUpdateManager(server, "tooling-2", rootDir.resolve("hot_update"), mock())
        manager.standaloneLoadManifestFile.parentFile?.mkdirs()
        manager.standaloneLoadManifestFile.writeText(Gson().toJson(manifest("ext-1", "ext-1", "external")))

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

        val activeManifest = Gson().fromJson(
            manager.standaloneLoadManifestFile.readText(),
            StandaloneHotUpdateManifest::class.java,
        )
        assertFalse(StandaloneBundleInstallService.shouldInstallRuntime(
            isCliInstalled = true,
            activeManifest = activeManifest,
            bundledReleaseBuildId = "tooling-2",
            juggRootDir = rootDir,
        ))
    }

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

    private fun ByteArray.md5(): String =
        MessageDigest.getInstance("MD5").digest(this).joinToString("") { "%02x".format(it) }

    private fun manifest(releaseBuildId: String, toolingReleaseBuildId: String, managedBy: String) =
        StandaloneHotUpdateManifest(
            schemaVersion = 1,
            runtimeApiVersion = 1,
            bootstrapApiVersion = 1,
            targetVersion = "4.0.0-SNAPSHOT",
            releaseBuildId = releaseBuildId,
            releaseChannel = "snapshot",
            toolingReleaseBuildId = toolingReleaseBuildId,
            managedBy = managedBy,
            jarFileNames = listOf("main.jar"),
            jarSha256 = mapOf("main.jar" to "sha256"),
        )
}
