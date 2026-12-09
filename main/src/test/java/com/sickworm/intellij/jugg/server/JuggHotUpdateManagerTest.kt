package com.sickworm.intellij.jugg.server

import com.sickworm.intellij.jugg.project.runtime.HotUpdateLoadManifest
import com.sickworm.intellij.jugg.project.runtime.StandaloneHotUpdateManifest
import com.sickworm.intellij.jugg.project.runtime.withGlobalResourceLock
import com.sickworm.intellij.jugg.server.protocols.HotUpdateData
import com.sickworm.intellij.jugg.server.protocols.JarFileInfo
import com.google.gson.Gson
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.mock
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class JuggHotUpdateManagerTest {

    @Test
    fun `network download does not hold global resource lock`() {
        val rootDir = Files.createTempDirectory("jugg-unlocked-update-download").toFile()
        val content = "runtime".toByteArray()
        val downloadStarted = CountDownLatch(1)
        val releaseDownload = CountDownLatch(1)
        val resourceLockAcquired = CountDownLatch(1)
        val updateFailure = AtomicReference<Throwable?>()
        val server = mock<JuggServer> {
            on { downloadFile(any(), any()) } doAnswer { invocation ->
                downloadStarted.countDown()
                releaseDownload.await(5, TimeUnit.SECONDS)
                invocation.getArgument<File>(1).apply {
                    parentFile?.mkdirs()
                    writeBytes(content)
                }
                Unit
            }
        }
        val manager = newManager(rootDir, server)
        val updateThread = Thread {
            runCatching { manager.prepareUpdate(updateData(false, "runtime.jar", content)) }
                .onFailure(updateFailure::set)
        }
        val resourceThread = Thread {
            withGlobalResourceLock("Update runtime settings") { resourceLockAcquired.countDown() }
        }

        updateThread.start()
        assertTrue(downloadStarted.await(5, TimeUnit.SECONDS))
        resourceThread.start()
        try {
            assertTrue(resourceLockAcquired.await(500, TimeUnit.MILLISECONDS))
        } finally {
            releaseDownload.countDown()
            updateThread.join(5_000)
            resourceThread.join(5_000)
        }
        assertFalse(updateThread.isAlive)
        assertFalse(resourceThread.isAlive)
        assertEquals(null, updateFailure.get())
    }

    @Test
    fun `slower concurrent update cannot overwrite a newer commit`() {
        val rootDir = Files.createTempDirectory("jugg-superseded-update").toFile()
        val oldContent = "old".toByteArray()
        val newContent = "new".toByteArray()
        val oldDownloadStarted = CountDownLatch(1)
        val releaseOldDownload = CountDownLatch(1)
        val oldFailure = AtomicReference<Throwable?>()
        val server = mock<JuggServer> {
            on { downloadFile(any(), any()) } doAnswer { invocation ->
                val target = invocation.getArgument<File>(1)
                target.parentFile?.mkdirs()
                if (invocation.getArgument<String>(0).endsWith("old.jar")) {
                    oldDownloadStarted.countDown()
                    releaseOldDownload.await(5, TimeUnit.SECONDS)
                    target.writeBytes(oldContent)
                } else {
                    target.writeBytes(newContent)
                }
                Unit
            }
        }
        val oldData = updateData(false, "old.jar", oldContent).copy(targetVersion = "4.1.0")
        val newData = updateData(false, "new.jar", newContent).copy(targetVersion = "4.2.0")
        val oldThread = Thread {
            runCatching { newManager(rootDir, server).prepareUpdate(oldData) }
                .onFailure(oldFailure::set)
        }

        oldThread.start()
        assertTrue(oldDownloadStarted.await(5, TimeUnit.SECONDS))
        try {
            newManager(rootDir, server).prepareUpdate(newData)
        } finally {
            releaseOldDownload.countDown()
        }
        oldThread.join(5_000)

        assertTrue(oldFailure.get()?.message?.contains("superseded") == true)
        val manager = newManager(rootDir, server)
        assertEquals(listOf("new.jar"), manager.resolveLoadManifest("standalone-build-1")?.jarFileNames)
        assertTrue(manager.hotUpdateDataFile.readText().contains("4.2.0"))
        assertFalse(manager.storageDir.resolve("old.jar").exists())
        assertTrue(manager.hotUpdateDir.listFiles().orEmpty().none { it.name.startsWith(".prepare-") })
    }

    @Test
    fun `legacy hot update JSON keeps standalone fields absent`() {
        val data = Gson().fromJson(
            """{"isNeedUpdate":true,"targetVersion":"4.0","updateInfo":null,"jarFileInfos":[],"isNeedReinstall":false}""",
            HotUpdateData::class.java,
        )

        assertTrue(data.standaloneJarFileInfos.orEmpty().isEmpty())
        assertEquals(null, data.standaloneBundleFileInfo)
    }

    @Test
    fun `compatible update publishes independent idea and standalone manifests`() {
        val rootDir = Files.createTempDirectory("jugg-dual-runtime-update").toFile()
        val idea = "idea".toByteArray()
        val standalone = "standalone".toByteArray()
        val server = downloadServer(mapOf("https://server/idea.jar" to idea, "https://server/standalone.jar" to standalone))
        val manager = newManager(rootDir, server)
        seedStandaloneManifest(
            manager = manager,
            releaseBuildId = "release-1",
            toolingReleaseBuildId = "tooling-1",
            managedBy = "idea",
            jarFileNames = listOf("old-standalone.jar"),
        )
        val data = updateData(false, "idea.jar", idea).copy(
            releaseBuildId = "release-2",
            releaseChannel = "stable",
            standaloneJarFileInfos = listOf(JarFileInfo("standalone.jar", "https://server/standalone.jar", standalone.md5())),
        )

        manager.prepareUpdate(data)

        assertEquals(listOf("idea.jar"), manager.resolveLoadManifest("standalone-build-1")?.jarFileNames)
        val standaloneManifest = manager.resolveStandaloneLoadManifest()
        assertEquals(listOf("standalone.jar"), standaloneManifest?.jarFileNames)
        assertEquals("release-2", standaloneManifest?.releaseBuildId)
        assertEquals("tooling-1", standaloneManifest?.toolingReleaseBuildId)
        assertEquals("idea", standaloneManifest?.managedBy)
    }

    @Test
    fun `server file names reject traversal and platform separators`() {
        val rootDir = Files.createTempDirectory("jugg-invalid-update-name").toFile()
        val content = "jar".toByteArray()
        val manager = newManager(rootDir, downloadServer(emptyMap()))

        listOf("../runtime.jar", "/runtime.jar", "dir/runtime.jar", "dir\\runtime.jar", "bad\u0000.jar").forEach { name ->
            assertFailsWith<IllegalArgumentException>(name) {
                manager.prepareUpdate(updateData(false, name, content))
            }
        }
    }

    @Test
    fun `reinstall candidate activates only for the exact plugin build`() {
        val rootDir = Files.createTempDirectory("jugg-reinstall-identity").toFile()
        val standalone = "standalone".toByteArray()
        val bundle = "bundle".toByteArray()
        val server = downloadServer(mapOf(
            "https://server/standalone.jar" to standalone,
            "https://server/standalone.zip" to bundle,
        ))
        val manager = newManager(rootDir, server)
        seedStandaloneManifest(
            manager = manager,
            releaseBuildId = "release-1",
            toolingReleaseBuildId = "tooling-1",
            managedBy = "idea",
            jarFileNames = listOf("old-standalone.jar"),
        )
        val data = updateData(true, "idea.jar", "idea".toByteArray()).copy(
            jarFileInfos = emptyList(),
            releaseBuildId = "release-2",
            releaseChannel = "stable",
            standaloneJarFileInfos = listOf(JarFileInfo("standalone.jar", "https://server/standalone.jar", standalone.md5())),
            standaloneBundleFileInfo = JarFileInfo("standalone.zip", "https://server/standalone.zip", bundle.md5()),
        )

        manager.prepareUpdate(data)

        assertFalse(manager.activateReinstallCandidate("other-build"))
        assertEquals("release-1", manager.resolveStandaloneLoadManifest()?.releaseBuildId)
        assertTrue(manager.activateReinstallCandidate("release-2"))
        val activated = manager.resolveStandaloneLoadManifest()
        assertEquals("release-2", activated?.releaseBuildId)
        assertEquals("tooling-1", activated?.toolingReleaseBuildId)
        assertEquals("idea", activated?.managedBy)
        assertFalse(manager.candidatesDir.resolve("release-2").exists())
    }

    @Test
    fun `update notifications are published and consumed by the hot update store`() {
        val rootDir = Files.createTempDirectory("jugg-update-notification").toFile()
        val content = "runtime".toByteArray()
        val manager = newManager(rootDir, downloadServer(mapOf("https://server/runtime.jar" to content)))
        val data = updateData(false, "runtime.jar", content)
        manager.prepareUpdate(data)

        assertTrue(manager.publishUpdateNotification(data))

        assertTrue(manager.hasHotUpdateNotification())
        assertEquals(data.targetVersion, manager.consumeHotUpdateNotification()?.targetVersion)
        assertFalse(manager.hasHotUpdateNotification())

        val reinstallData = data.copy(isNeedReinstall = true)
        manager.prepareUpdate(reinstallData)
        assertTrue(manager.publishUpdateNotification(reinstallData))

        assertEquals(data.targetVersion, manager.readInstallUpdateNotification()?.targetVersion)
        assertTrue(manager.clearInstallUpdateNotification(reinstallData))
        assertEquals(null, manager.readInstallUpdateNotification())
    }

    @Test
    fun `stale update cannot publish or clear a newer notification`() {
        val rootDir = Files.createTempDirectory("jugg-stale-update-notification").toFile()
        val oldContent = "old".toByteArray()
        val newContent = "new".toByteArray()
        val server = downloadServer(mapOf(
            "https://server/old.jar" to oldContent,
            "https://server/new.jar" to newContent,
        ))
        val manager = newManager(rootDir, server)
        val oldData = updateData(false, "old.jar", oldContent).copy(targetVersion = "4.1.0")
        val newData = updateData(true, "new.jar", newContent).copy(targetVersion = "4.2.0")

        manager.prepareUpdate(oldData)
        manager.prepareUpdate(newData)

        assertFalse(manager.publishUpdateNotification(oldData))
        assertTrue(manager.publishUpdateNotification(newData))
        assertFalse(manager.clearInstallUpdateNotification(oldData))
        assertEquals(newData, manager.readInstallUpdateNotification())
    }

    @Test
    fun `compatible update downloads validates and publishes runtime manifest`() {
        val rootDir = Files.createTempDirectory("jugg-runtime-update").toFile()
        val content = "runtime jar".toByteArray()
        val server = downloadServer(mapOf("https://server/runtime.jar" to content))
        val manager = JuggHotUpdateManager(
            server,
            "standalone-build-1",
            rootDir.resolve("hot_update"),
            mock(),
        )

        manager.prepareUpdate(updateData(false, "runtime.jar", content))

        assertEquals(content.toList(), manager.storageDir.resolve("runtime.jar").readBytes().toList())
        assertEquals(
            listOf("runtime.jar"),
            manager.resolveLoadManifest("standalone-build-1")?.jarFileNames,
        )
    }

    @Test
    fun `reinstall update records verified jars without replacing active manifest`() {
        val rootDir = Files.createTempDirectory("jugg-runtime-reinstall").toFile()
        val server = downloadServer(mapOf("https://server/reinstall.jar" to "reinstall jar".toByteArray()))
        val manager = JuggHotUpdateManager(
            server,
            "standalone-build-1",
            rootDir.resolve("hot_update"),
            mock(),
        )
        manager.publishLoadManifest(
            com.sickworm.intellij.jugg.project.runtime.HotUpdateLoadManifest(
                "standalone-build-1",
                listOf("active.jar"),
            )
        )
        val content = "reinstall jar".toByteArray()

        manager.prepareUpdate(updateData(true, "reinstall.jar", content))

        assertEquals(
            listOf("active.jar"),
            manager.resolveLoadManifest("standalone-build-1")?.jarFileNames,
        )
        assertTrue(manager.hotUpdateDataFile.readText().contains("reinstall.jar"))
    }

    @Test
    fun `reinstall update keeps reused expired jar for host installation`() {
        val rootDir = Files.createTempDirectory("jugg-runtime-reinstall-expired").toFile()
        val content = "reinstall jar".toByteArray()
        val manager = newManager(rootDir, downloadServer(emptyMap()))
        manager.storageDir.mkdirs()
        val cachedJar = manager.storageDir.resolve("reinstall.jar").apply {
            writeBytes(content)
            setLastModified(System.currentTimeMillis() - 91L * 24 * 60 * 60 * 1000)
        }

        val result = manager.prepareUpdate(updateData(true, cachedJar.name, content))

        assertEquals(cachedJar, result.jarFiles.single())
        assertTrue(cachedJar.exists())
    }

    @Test
    fun `invalid download is rejected without publishing jar or metadata`() {
        val rootDir = Files.createTempDirectory("jugg-runtime-invalid-update").toFile()
        val server = downloadServer(mapOf("https://server/runtime.jar" to "corrupt".toByteArray()))
        val manager = JuggHotUpdateManager(
            server,
            "standalone-build-1",
            rootDir.resolve("hot_update"),
            mock(),
        )
        val expected = "expected".toByteArray()

        assertFailsWith<IllegalStateException> {
            manager.prepareUpdate(updateData(false, "runtime.jar", expected))
        }

        assertFalse(manager.storageDir.resolve("runtime.jar").exists())
        assertFalse(manager.hotUpdateDataFile.exists())
        assertFalse(manager.loadManifestFile.exists())
        assertTrue(manager.hotUpdateDir.listFiles().orEmpty().none { it.name.startsWith(".prepare-") })
    }

    @Test
    fun `cleanup removes only unreferenced jars older than ninety days`() {
        val rootDir = Files.createTempDirectory("jugg-hot-update-cleanup").toFile()
        val server = downloadServer(emptyMap())
        val manager = newManager(rootDir, server)
        manager.storageDir.mkdirs()
        val nowMillis = 1_800_000_000_000L
        val expiredMillis = nowMillis - 91L * 24 * 60 * 60 * 1000
        val recentMillis = nowMillis - 89L * 24 * 60 * 60 * 1000
        val activeJar = manager.storageDir.resolve("active.jar").apply {
            writeText("active")
            setLastModified(expiredMillis)
        }
        val expiredJar = manager.storageDir.resolve("expired.jar").apply {
            writeText("expired")
            setLastModified(expiredMillis)
        }
        val recentJar = manager.storageDir.resolve("recent.jar").apply {
            writeText("recent")
            setLastModified(recentMillis)
        }
        val standaloneJar = manager.storageDir.resolve("standalone.jar").apply {
            writeText("standalone")
            setLastModified(expiredMillis)
        }
        manager.standaloneLoadManifestFile.writeText(Gson().toJson(StandaloneHotUpdateManifest(
            1, 1, 1, "4.0", "build", "stable", "build", "external",
            listOf(standaloneJar.name), mapOf(standaloneJar.name to "sha"),
        )))
        manager.publishLoadManifest(HotUpdateLoadManifest("standalone-build-1", listOf(activeJar.name)))

        manager.cleanupExpiredJars(nowMillis)

        assertTrue(activeJar.exists())
        assertFalse(expiredJar.exists())
        assertTrue(recentJar.exists())
        assertTrue(standaloneJar.exists())
    }

    @Test
    fun `compatible update does not create standalone manifest before standalone is installed`() {
        val rootDir = Files.createTempDirectory("jugg-standalone-uninstalled-compatible").toFile()
        val idea = "idea".toByteArray()
        val standalone = "standalone".toByteArray()
        val server = downloadServer(mapOf(
            "https://server/idea.jar" to idea,
            "https://server/standalone.jar" to standalone,
        ))
        val manager = newManager(rootDir, server)
        val data = updateData(false, "idea.jar", idea).copy(
            releaseBuildId = "release-2",
            releaseChannel = "stable",
            standaloneJarFileInfos = listOf(JarFileInfo("standalone.jar", "https://server/standalone.jar", standalone.md5())),
        )

        manager.prepareUpdate(data)

        assertEquals(listOf("idea.jar"), manager.resolveLoadManifest("standalone-build-1")?.jarFileNames)
        assertEquals(null, manager.resolveStandaloneLoadManifest())
        assertFalse(manager.standaloneLoadManifestFile.exists())
    }

    @Test
    fun `reinstall candidate activation does not create standalone manifest before standalone is installed`() {
        val rootDir = Files.createTempDirectory("jugg-standalone-uninstalled-reinstall").toFile()
        val standalone = "standalone".toByteArray()
        val bundle = "bundle".toByteArray()
        val server = downloadServer(mapOf(
            "https://server/standalone.jar" to standalone,
            "https://server/standalone.zip" to bundle,
        ))
        val manager = newManager(rootDir, server)
        val data = updateData(true, "idea.jar", "idea".toByteArray()).copy(
            jarFileInfos = emptyList(),
            releaseBuildId = "release-2",
            releaseChannel = "stable",
            standaloneJarFileInfos = listOf(JarFileInfo("standalone.jar", "https://server/standalone.jar", standalone.md5())),
            standaloneBundleFileInfo = JarFileInfo("standalone.zip", "https://server/standalone.zip", bundle.md5()),
        )

        manager.prepareUpdate(data)

        assertFalse(manager.activateReinstallCandidate("release-2"))
        assertEquals(null, manager.resolveStandaloneLoadManifest())
        assertFalse(manager.standaloneLoadManifestFile.exists())
        assertFalse(manager.candidatesDir.resolve("release-2").exists())
    }

    @Test
    fun `external standalone manifest is upgraded by newer compatible update and reinstall activation`() {
        val rootDir = Files.createTempDirectory("jugg-standalone-external-upgrade").toFile()
        val idea = "idea".toByteArray()
        val standalone2 = "standalone-2".toByteArray()
        val standalone3 = "standalone-3".toByteArray()
        val bundle3 = "bundle-3".toByteArray()
        val server = downloadServer(mapOf(
            "https://server/idea.jar" to idea,
            "https://server/standalone-2.jar" to standalone2,
            "https://server/standalone-3.jar" to standalone3,
            "https://server/standalone-3.zip" to bundle3,
        ))
        val manager = newManager(rootDir, server)
        seedStandaloneManifest(
            manager = manager,
            targetVersion = "4.0.6-SNAPSHOT",
            releaseBuildId = "20261208073532479-ext1",
            toolingReleaseBuildId = "20261208073532479-ext1",
            managedBy = "external",
            jarFileNames = listOf("ext.jar"),
        )

        val compatibleData = updateData(false, "idea.jar", idea).copy(
            targetVersion = "4.1.0",
            releaseBuildId = "20261209080000000-rel2",
            releaseChannel = "stable",
            standaloneJarFileInfos = listOf(JarFileInfo("standalone-2.jar", "https://server/standalone-2.jar", standalone2.md5())),
        )
        manager.prepareUpdate(compatibleData)

        val afterCompatible = manager.resolveStandaloneLoadManifest()
        assertEquals("external", afterCompatible?.managedBy)
        assertEquals("4.1.0", afterCompatible?.targetVersion)
        assertEquals("20261209080000000-rel2", afterCompatible?.releaseBuildId)
        assertEquals("20261208073532479-ext1", afterCompatible?.toolingReleaseBuildId)
        assertEquals(listOf("standalone-2.jar"), afterCompatible?.jarFileNames)

        val reinstallData = updateData(true, "idea.jar", idea).copy(
            targetVersion = "4.2.0",
            jarFileInfos = emptyList(),
            releaseBuildId = "20261210080000000-rel3",
            releaseChannel = "stable",
            standaloneJarFileInfos = listOf(JarFileInfo("standalone-3.jar", "https://server/standalone-3.jar", standalone3.md5())),
            standaloneBundleFileInfo = JarFileInfo("standalone-3.zip", "https://server/standalone-3.zip", bundle3.md5()),
        )
        manager.prepareUpdate(reinstallData)

        assertTrue(manager.activateReinstallCandidate("20261210080000000-rel3"))
        val afterReinstall = manager.resolveStandaloneLoadManifest()
        assertEquals("external", afterReinstall?.managedBy)
        assertEquals("4.2.0", afterReinstall?.targetVersion)
        assertEquals("20261210080000000-rel3", afterReinstall?.releaseBuildId)
        assertEquals(listOf("standalone-3.jar"), afterReinstall?.jarFileNames)
        assertFalse(manager.candidatesDir.resolve("20261210080000000-rel3").exists())
    }

    @Test
    fun `newer active standalone manifest is not downgraded by older compatible update or reinstall activation`() {
        val rootDir = Files.createTempDirectory("jugg-standalone-no-downgrade").toFile()
        val idea = "idea".toByteArray()
        val standaloneOld = "standalone-old".toByteArray()
        val bundleOld = "bundle-old".toByteArray()
        val server = downloadServer(mapOf(
            "https://server/idea.jar" to idea,
            "https://server/standalone-old.jar" to standaloneOld,
            "https://server/standalone-old.zip" to bundleOld,
        ))
        val manager = newManager(rootDir, server)
        seedStandaloneManifest(
            manager = manager,
            targetVersion = "4.2.0",
            releaseBuildId = "20261210080000000-new1",
            toolingReleaseBuildId = "20261210080000000-new1",
            managedBy = "external",
            jarFileNames = listOf("newer.jar"),
        )

        val olderCompatible = updateData(false, "idea.jar", idea).copy(
            targetVersion = "4.1.0",
            releaseBuildId = "20261209080000000-old1",
            releaseChannel = "stable",
            standaloneJarFileInfos = listOf(JarFileInfo("standalone-old.jar", "https://server/standalone-old.jar", standaloneOld.md5())),
        )
        manager.prepareUpdate(olderCompatible)

        val afterCompatible = manager.resolveStandaloneLoadManifest()
        assertEquals("4.2.0", afterCompatible?.targetVersion)
        assertEquals("20261210080000000-new1", afterCompatible?.releaseBuildId)
        assertEquals(listOf("newer.jar"), afterCompatible?.jarFileNames)

        val olderSameVersionReinstall = updateData(true, "idea.jar", idea).copy(
            targetVersion = "4.2.0",
            jarFileInfos = emptyList(),
            releaseBuildId = "20261210070000000-old2",
            releaseChannel = "stable",
            standaloneJarFileInfos = listOf(JarFileInfo("standalone-old.jar", "https://server/standalone-old.jar", standaloneOld.md5())),
            standaloneBundleFileInfo = JarFileInfo("standalone-old.zip", "https://server/standalone-old.zip", bundleOld.md5()),
        )
        manager.prepareUpdate(olderSameVersionReinstall)

        assertFalse(manager.activateReinstallCandidate("20261210070000000-old2"))
        val afterReinstall = manager.resolveStandaloneLoadManifest()
        assertEquals("4.2.0", afterReinstall?.targetVersion)
        assertEquals("20261210080000000-new1", afterReinstall?.releaseBuildId)
        assertEquals(listOf("newer.jar"), afterReinstall?.jarFileNames)
        assertFalse(manager.candidatesDir.resolve("20261210070000000-old2").exists())
    }

    @Test
    fun `compatible update rejects invalid standalone releaseBuildId without mutating idea manifest`() {
        val rootDir = Files.createTempDirectory("jugg-invalid-standalone-build-id").toFile()
        val newIdea = "new-idea".toByteArray()
        val standalone = "standalone".toByteArray()
        val server = downloadServer(mapOf(
            "https://server/new.jar" to newIdea,
            "https://server/standalone.jar" to standalone,
        ))
        val manager = newManager(rootDir, server)
        manager.publishLoadManifest(HotUpdateLoadManifest("standalone-build-1", listOf("active.jar")))
        seedStandaloneManifest(
            manager = manager,
            releaseBuildId = "release-1",
            toolingReleaseBuildId = "tooling-1",
            managedBy = "idea",
            jarFileNames = listOf("old-standalone.jar"),
        )

        listOf(null, "", " ", "../escape", "bad/id").forEach { invalidBuildId ->
            val data = updateData(false, "new.jar", newIdea).copy(
                releaseBuildId = invalidBuildId,
                standaloneJarFileInfos = listOf(JarFileInfo("standalone.jar", "https://server/standalone.jar", standalone.md5())),
            )
            assertFailsWith<IllegalArgumentException>("releaseBuildId=$invalidBuildId") {
                manager.prepareUpdate(data)
            }
            assertEquals(listOf("active.jar"), manager.resolveLoadManifest("standalone-build-1")?.jarFileNames)
            assertEquals("release-1", manager.resolveStandaloneLoadManifest()?.releaseBuildId)
            assertFalse(manager.hotUpdateDataFile.exists())
        }
    }

    @Test
    fun `standalone-only compatible update preserves active idea load manifest`() {
        val rootDir = Files.createTempDirectory("jugg-standalone-only-update").toFile()
        val standalone = "standalone".toByteArray()
        val server = downloadServer(mapOf("https://server/standalone.jar" to standalone))
        val manager = newManager(rootDir, server)
        manager.publishLoadManifest(HotUpdateLoadManifest("standalone-build-1", listOf("active.jar")))
        seedStandaloneManifest(
            manager = manager,
            releaseBuildId = "release-1",
            toolingReleaseBuildId = "tooling-1",
            managedBy = "idea",
            jarFileNames = listOf("old-standalone.jar"),
        )
        val data = HotUpdateData(
            isNeedUpdate = true,
            targetVersion = "4.1.1",
            updateInfo = null,
            jarFileInfos = emptyList(),
            isNeedReinstall = false,
            standaloneJarFileInfos = listOf(JarFileInfo("standalone.jar", "https://server/standalone.jar", standalone.md5())),
            releaseBuildId = "release-2",
            releaseChannel = "stable",
        )

        manager.prepareUpdate(data)

        assertEquals(listOf("active.jar"), manager.resolveLoadManifest("standalone-build-1")?.jarFileNames)
        val standaloneManifest = manager.resolveStandaloneLoadManifest()
        assertEquals(listOf("standalone.jar"), standaloneManifest?.jarFileNames)
        assertEquals("release-2", standaloneManifest?.releaseBuildId)
        assertEquals("tooling-1", standaloneManifest?.toolingReleaseBuildId)
        assertEquals("idea", standaloneManifest?.managedBy)
    }

    @Test
    fun `failed bundle candidate publish preserves existing candidate`() {
        val rootDir = Files.createTempDirectory("jugg-bundle-candidate-preserve").toFile()
        val bundle1 = "bundle-1".toByteArray()
        val bundle2 = "bundle-2".toByteArray()
        val server = downloadServer(mapOf(
            "https://server/standalone-1.zip" to bundle1,
            "https://server/standalone-2.zip" to bundle2,
        ))
        val manager = newManager(rootDir, server)
        val firstReinstall = HotUpdateData(
            isNeedUpdate = true,
            targetVersion = "4.1.0",
            updateInfo = null,
            jarFileInfos = emptyList(),
            isNeedReinstall = true,
            standaloneBundleFileInfo = JarFileInfo("standalone-1.zip", "https://server/standalone-1.zip", bundle1.md5()),
            releaseBuildId = "release-1",
            releaseChannel = "stable",
        )
        manager.prepareUpdate(firstReinstall)
        val existingCandidate = manager.candidatesDir.resolve("release-1/standalone.zip")
        assertEquals("bundle-1", existingCandidate.readText())

        // Create a non-empty directory at the target file path so moving the new candidate fails.
        val blocker = manager.candidatesDir.resolve("release-2/standalone.zip/blocker")
        blocker.parentFile.mkdirs()
        blocker.writeText("block")

        val secondReinstall = HotUpdateData(
            isNeedUpdate = true,
            targetVersion = "4.2.0",
            updateInfo = null,
            jarFileInfos = emptyList(),
            isNeedReinstall = true,
            standaloneBundleFileInfo = JarFileInfo("standalone-2.zip", "https://server/standalone-2.zip", bundle2.md5()),
            releaseBuildId = "release-2",
            releaseChannel = "stable",
        )
        assertFailsWith<IOException> {
            manager.prepareUpdate(secondReinstall)
        }
        assertTrue(existingCandidate.isFile)
        assertEquals("bundle-1", existingCandidate.readText())

        manager.candidatesDir.resolve("release-2").deleteRecursively()
        manager.prepareUpdate(secondReinstall)
        assertEquals("bundle-2", manager.candidatesDir.resolve("release-2/standalone.zip").readText())
        assertFalse(manager.candidatesDir.resolve("release-1").exists())
    }

    @Test
    fun `activateReinstallCandidate rejects invalid build id`() {
        val rootDir = Files.createTempDirectory("jugg-invalid-activate-build-id").toFile()
        val manager = newManager(rootDir, downloadServer(emptyMap()))
        val preserved = manager.candidatesDir.resolve("release-1/standalone.zip").apply {
            parentFile.mkdirs()
            writeText("bundle-1")
        }

        listOf("", " ", ".", "..", "../escape", "a/b", "a\\b", "bad\u0000id").forEach { invalidBuildId ->
            assertFailsWith<IllegalArgumentException>("activePluginBuildId=$invalidBuildId") {
                manager.activateReinstallCandidate(invalidBuildId)
            }
        }
        assertTrue(preserved.isFile)
        assertEquals("bundle-1", preserved.readText())
    }

    private fun seedStandaloneManifest(
        manager: JuggHotUpdateManager,
        releaseBuildId: String,
        toolingReleaseBuildId: String,
        managedBy: String,
        jarFileNames: List<String>,
        targetVersion: String = "4.0.0",
    ) {
        manager.standaloneLoadManifestFile.parentFile?.mkdirs()
        manager.standaloneLoadManifestFile.writeText(Gson().toJson(StandaloneHotUpdateManifest(
            schemaVersion = 1,
            runtimeApiVersion = 1,
            bootstrapApiVersion = 1,
            targetVersion = targetVersion,
            releaseBuildId = releaseBuildId,
            releaseChannel = "stable",
            toolingReleaseBuildId = toolingReleaseBuildId,
            managedBy = managedBy,
            jarFileNames = jarFileNames,
            jarSha256 = jarFileNames.associateWith { "sha" },
        )))
    }

    private fun updateData(isNeedReinstall: Boolean, name: String, content: ByteArray): HotUpdateData {
        return HotUpdateData(
            isNeedUpdate = true,
            targetVersion = "4.1.0",
            updateInfo = null,
            jarFileInfos = listOf(JarFileInfo(name, "https://server/$name", content.md5())),
            isNeedReinstall = isNeedReinstall,
        )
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

    private fun newManager(rootDir: File, server: JuggServer, buildTime: String = "standalone-build-1"): JuggHotUpdateManager {
        return JuggHotUpdateManager(
            server,
            buildTime,
            rootDir.resolve("hot_update"),
            mock(),
        )
    }

    private fun ByteArray.md5(): String = MessageDigest.getInstance("MD5").digest(this).joinToString("") { "%02x".format(it) }

}
