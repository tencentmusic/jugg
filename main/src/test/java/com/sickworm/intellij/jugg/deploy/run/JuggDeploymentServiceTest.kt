package com.sickworm.intellij.jugg.deploy.run

import com.intellij.openapi.diagnostic.Logger
import com.sickworm.intellij.jugg.deploy.CachedOverlayId
import com.sickworm.intellij.jugg.deploy.IDeployStateManager
import com.sickworm.intellij.jugg.deploy.api.Apk
import com.sickworm.intellij.jugg.deploy.api.ILogger
import com.sickworm.intellij.jugg.deploy.cache.JuggDeploymentCacheStore
import com.sickworm.intellij.jugg.project.runtime.IHostTaskExecutor
import com.sickworm.intellij.jugg.project.runtime.JuggPathManager
import com.sickworm.intellij.jugg.project.runtime.RuntimeOwnerStore
import com.sickworm.intellij.jugg.project.runtime.TaskRunnerManager
import com.sickworm.intellij.jugg.server.JuggServer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import java.io.File
import java.io.FileNotFoundException
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class JuggDeploymentServiceTest {

    @Test
    fun `memory cache reloads disk snapshot after another runtime writes`() {
        val pathManager = JuggPathManager(Files.createTempDirectory("jugg-service-cache").toFile())
        val first = createService(pathManager, "idea")
        val second = createService(pathManager, "standalone")
        val logger = mock<ILogger>()

        first.service.storeEntry("device", "package", listOf(apk(File(pathManager.projectDir, "first.apk").apply { createNewFile() }.path)), overlay("first"), first.executor, logger)
        assertEquals("first", first.service.loadEntry("device", "package", first.executor, logger)?.overlayId?.sha)

        second.service.storeEntry("device", "package", listOf(apk(File(pathManager.projectDir, "second.apk").apply { createNewFile() }.path)), overlay("second"), second.executor, logger)

        assertEquals("second", first.service.loadEntry("device", "package", first.executor, logger)?.overlayId?.sha)
    }

    @Test
    fun `memory cache rebuilds runtime objects for the active executor`() {
        val pathManager = JuggPathManager(Files.createTempDirectory("jugg-service-owner").toFile())
        val first = createService(pathManager, "idea")
        val secondExecutor = createExecutor("second")
        val logger = mock<ILogger>()

        first.service.storeEntry("device", "package", listOf(apk(File(pathManager.projectDir, "base.apk").apply { createNewFile() }.path)), overlay("stored"), first.executor, logger)

        val restored = first.service.loadEntry("device", "package", secondExecutor, logger)

        assertEquals("second", restored?.raw)
    }

    @Test
    fun `missing in-memory APK is rejected without invalidating another device`() {
        val pathManager = JuggPathManager(Files.createTempDirectory("jugg-service-stale").toFile())
        val fixture = createService(pathManager, "idea")
        val staleApk = File(pathManager.projectDir, "stale.apk").apply { createNewFile() }
        val currentApk = File(pathManager.projectDir, "current.apk").apply { createNewFile() }
        val logger = mock<ILogger>()
        fixture.service.storeEntry("old-device", "package", listOf(apk(staleApk.path)), overlay("old"), fixture.executor, logger)
        fixture.service.storeEntry("current-device", "package", listOf(apk(currentApk.path)), overlay("current"), fixture.executor, logger)
        fixture.service.loadEntry("old-device", "package", fixture.executor, logger)
        staleApk.delete()

        assertThrows(FileNotFoundException::class.java) {
            fixture.service.loadEntry("old-device", "package", fixture.executor, logger)
        }
        assertNull(fixture.service.loadCachedOverlayId("old-device", "package", mock<Logger>()))
        assertEquals("current", fixture.service.loadEntry("current-device", "package", fixture.executor, logger)?.overlayId?.sha)
    }

    @Test
    fun `loadCachedOverlayId reuses memory cache across executors without reparsing or evicting`() {
        val pathManager = JuggPathManager(Files.createTempDirectory("jugg-service-overlay-hit").toFile())
        val defaultExecutor = createExecutor("facade")
        val sessionExecutor = createExecutor("session")
        val store = JuggDeploymentCacheStore(pathManager.deploymentCacheDbFile, createTaskRunnerManager(pathManager, "idea"))
        val service = JuggDeploymentService(pathManager, store, defaultExecutor)
        val apkFile = File(pathManager.projectDir, "base.apk").apply { createNewFile() }
        val logger = mock<ILogger>()

        service.storeEntry("device", "package", listOf(apk(apkFile.path)), overlay("stored"), sessionExecutor, logger)

        val cachedOverlay = service.loadCachedOverlayId("device", "package", mock<Logger>())
        val loadedEntry = service.loadEntry("device", "package", sessionExecutor, logger)

        assertEquals(CachedOverlayId(sha = "stored", isBaseInstall = false), cachedOverlay)
        assertEquals("session", loadedEntry?.raw)
        assertEquals("stored", loadedEntry?.overlayId?.sha)
        verify(defaultExecutor, never()).parseApks(any())
        verify(sessionExecutor, never()).parseApks(any())

        assertTrue(apkFile.delete())
        assertNull(service.loadCachedOverlayId("device", "package", mock<Logger>()))
        verify(defaultExecutor, never()).parseApks(any())
        verify(sessionExecutor, never()).parseApks(any())
    }

    @Test
    fun `loadCachedOverlayId reads disk metadata without parsing APKs or evicting session cache`() {
        val pathManager = JuggPathManager(Files.createTempDirectory("jugg-service-overlay-cold").toFile())
        val writer = createService(pathManager, "idea")
        val defaultExecutor = createExecutor("facade")
        val sessionExecutor = createExecutor("session")
        val reader = JuggDeploymentService(
            pathManager,
            JuggDeploymentCacheStore(pathManager.deploymentCacheDbFile, createTaskRunnerManager(pathManager, "idea")),
            defaultExecutor,
        )
        val firstApk = File(pathManager.projectDir, "first.apk").apply { createNewFile() }
        val secondApk = File(pathManager.projectDir, "second.apk").apply { createNewFile() }
        val logger = mock<ILogger>()

        writer.service.storeEntry("device", "package", listOf(apk(firstApk.path)), overlay("persisted"), writer.executor, logger)

        assertEquals(
            CachedOverlayId(sha = "persisted", isBaseInstall = false),
            reader.loadCachedOverlayId("device", "package", mock<Logger>()),
        )
        verify(defaultExecutor, never()).parseApks(any())

        assertEquals("session", reader.loadEntry("device", "package", sessionExecutor, logger)?.raw)
        verify(sessionExecutor, times(1)).parseApks(listOf(firstApk.path))

        assertEquals(
            CachedOverlayId(sha = "persisted", isBaseInstall = false),
            reader.loadCachedOverlayId("device", "package", mock<Logger>()),
        )
        assertEquals("session", reader.loadEntry("device", "package", sessionExecutor, logger)?.raw)
        verify(defaultExecutor, never()).parseApks(any())
        verify(sessionExecutor, times(1)).parseApks(any())

        writer.service.storeEntry(
            "device",
            "package",
            listOf(apk(secondApk.path)),
            overlay("updated", isBaseInstall = true),
            writer.executor,
            logger,
        )
        assertEquals(
            CachedOverlayId(sha = "updated", isBaseInstall = true),
            reader.loadCachedOverlayId("device", "package", mock<Logger>()),
        )
        verify(defaultExecutor, never()).parseApks(any())

        val staleReader = JuggDeploymentService(
            pathManager,
            JuggDeploymentCacheStore(pathManager.deploymentCacheDbFile, createTaskRunnerManager(pathManager, "idea")),
            defaultExecutor,
        )
        assertTrue(secondApk.delete())
        assertNull(staleReader.loadCachedOverlayId("device", "package", mock<Logger>()))
        verify(defaultExecutor, never()).parseApks(any())
    }

    @Test
    fun `constructing service does not block on held project write lock or claim runtime owner`() {
        val pathManager = JuggPathManager(Files.createTempDirectory("jugg-service-lazy-init").toFile())
        val standaloneTaskRunner = createTaskRunnerManager(pathManager, "standalone")
        val ideaTaskRunner = createTaskRunnerManager(pathManager, "idea")
        val ideaExecutor = createExecutor("idea")
        val lockHeld = CountDownLatch(1)
        val releaseLock = CountDownLatch(1)
        val constructed = CountDownLatch(1)

        val lockHolder = Thread {
            standaloneTaskRunner.runProjectWriteLocked("standalone build") {
                lockHeld.countDown()
                releaseLock.await(5, TimeUnit.SECONDS)
            }
        }
        val constructorThread = Thread {
            val store = JuggDeploymentCacheStore(pathManager.deploymentCacheDbFile, ideaTaskRunner)
            JuggDeploymentService(pathManager, store, ideaExecutor)
            constructed.countDown()
        }

        lockHolder.start()
        assertTrue(lockHeld.await(5, TimeUnit.SECONDS))
        assertEquals("standalone", RuntimeOwnerStore(pathManager.runtimeOwnerFile).read()?.runtimeType)

        constructorThread.start()
        val completedWithoutBlocking = try {
            constructed.await(500, TimeUnit.MILLISECONDS)
        } finally {
            releaseLock.countDown()
            lockHolder.join(5_000)
            constructorThread.join(5_000)
        }

        assertTrue(
            "Constructing JuggDeploymentService should not block on project write lock",
            completedWithoutBlocking,
        )
        assertEquals("standalone", RuntimeOwnerStore(pathManager.runtimeOwnerFile).read()?.runtimeType)
        assertNull(ideaTaskRunner.consumeRuntimeOwnerChange())
    }

    @Test
    fun `read-only service operations preserve existing runtime owner and reload after cross-runtime write`() {
        val pathManager = JuggPathManager(Files.createTempDirectory("jugg-service-read-owner").toFile())
        val standalone = createService(pathManager, "standalone")
        val logger = mock<ILogger>()
        val firstApk = File(pathManager.projectDir, "first.apk").apply { createNewFile() }
        val secondApk = File(pathManager.projectDir, "second.apk").apply { createNewFile() }

        standalone.service.storeEntry("device", "package", listOf(apk(firstApk.path)), overlay("first"), standalone.executor, logger)
        assertEquals("standalone", RuntimeOwnerStore(pathManager.runtimeOwnerFile).read()?.runtimeType)

        val idea = createService(pathManager, "idea")
        idea.service.preInit(mock<Logger>())
        assertEquals("first", idea.service.loadEntry("device", "package", idea.executor, logger)?.overlayId?.sha)
        assertEquals("first", idea.service.loadCachedOverlayId("device", "package", mock<Logger>())?.sha)
        assertEquals("standalone", RuntimeOwnerStore(pathManager.runtimeOwnerFile).read()?.runtimeType)
        assertNull(idea.taskRunnerManager.consumeRuntimeOwnerChange())

        standalone.service.storeEntry("device", "package", listOf(apk(secondApk.path)), overlay("second"), standalone.executor, logger)
        assertEquals("second", idea.service.loadEntry("device", "package", idea.executor, logger)?.overlayId?.sha)
        assertEquals("standalone", RuntimeOwnerStore(pathManager.runtimeOwnerFile).read()?.runtimeType)
        assertNull(idea.taskRunnerManager.consumeRuntimeOwnerChange())

        idea.service.storeEntry("device", "package", listOf(apk(secondApk.path)), overlay("third"), idea.executor, logger)
        assertEquals("idea", RuntimeOwnerStore(pathManager.runtimeOwnerFile).read()?.runtimeType)
    }

    private fun createService(pathManager: JuggPathManager, runtimeType: String): ServiceFixture {
        val executor = createExecutor(runtimeType)
        val taskRunnerManager = createTaskRunnerManager(pathManager, runtimeType)
        val store = JuggDeploymentCacheStore(pathManager.deploymentCacheDbFile, taskRunnerManager)
        return ServiceFixture(JuggDeploymentService(pathManager, store, executor), executor, taskRunnerManager)
    }

    private fun createExecutor(runtimeType: String): IApplyChangesExecutor {
        val executor = mock<IApplyChangesExecutor>()
        whenever(executor.parseApks(any())).doAnswer { invocation ->
            invocation.getArgument<List<String>>(0).map(::apk)
        }
        whenever(executor.createBaseOverlayId(any())).thenReturn(overlay("base", isBaseInstall = true))
        whenever(executor.buildOverlayId(any(), any())).doAnswer { invocation ->
            val files = invocation.getArgument<List<JuggOverlayFile>>(1)
            overlay(files.firstOrNull()?.path.orEmpty(), overlayFiles = files)
        }
        whenever(executor.createDeploymentCacheEntry(any(), any())).doAnswer { invocation ->
            val apks = invocation.getArgument<List<Apk>>(0)
            val overlayId = invocation.getArgument<JuggOverlayId>(1)
            JuggDeploymentCacheEntry(runtimeType, apks, overlayId)
        }
        return executor
    }

    private fun createTaskRunnerManager(pathManager: JuggPathManager, runtimeType: String): TaskRunnerManager {
        return TaskRunnerManager(
            logger = mock<Logger>(),
            deployStateManager = mock<IDeployStateManager>(),
            juggServer = mock<JuggServer>(),
            hostTaskExecutor = object : IHostTaskExecutor {
                override val isOnEdt: Boolean = false
                override fun submit(title: String, cancelText: String, showIndicator: Boolean, action: Runnable) = action.run()
            },
            pathManager = pathManager,
            runtimeType = runtimeType,
            runtimeVersion = "test",
            coroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
        )
    }

    private fun apk(path: String): Apk = Apk(path, path, path, "package", emptyList(), emptyList(), emptyList(), emptyMap())

    private fun overlay(
        sha: String, isBaseInstall: Boolean = false,
        overlayFiles: List<JuggOverlayFile> = listOf(JuggOverlayFile(sha, 1L)),
    ): JuggOverlayId = JuggOverlayId(Any(), sha, isBaseInstall, overlayFiles)

    private data class ServiceFixture(
        val service: JuggDeploymentService,
        val executor: IApplyChangesExecutor,
        val taskRunnerManager: TaskRunnerManager,
    )
}
