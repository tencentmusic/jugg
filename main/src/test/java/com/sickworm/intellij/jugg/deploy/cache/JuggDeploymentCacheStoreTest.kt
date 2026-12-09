package com.sickworm.intellij.jugg.deploy.cache

import com.intellij.openapi.diagnostic.Logger
import com.sickworm.intellij.jugg.deploy.IDeployStateManager
import com.sickworm.intellij.jugg.project.runtime.IHostTaskExecutor
import com.sickworm.intellij.jugg.project.runtime.JuggPathManager
import com.sickworm.intellij.jugg.project.runtime.RuntimeOwnerStore
import com.sickworm.intellij.jugg.project.runtime.TaskRunnerManager
import com.sickworm.intellij.jugg.server.JuggServer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import java.io.File
import java.io.FileNotFoundException
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.kotlin.mock
import java.lang.Runnable
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class JuggDeploymentCacheStoreTest {

    @Test
    fun `cache is isolated by project and persisted with atomic replacement`() {
        val firstPathManager = JuggPathManager(Files.createTempDirectory("jugg-cache-first").toFile())
        val secondPathManager = JuggPathManager(Files.createTempDirectory("jugg-cache-second").toFile())
        val entry = cacheEntry(File(firstPathManager.projectDir, "first.apk").apply { createNewFile() }.path)

        createStore(firstPathManager).store("device", "package", entry)

        assertEquals(entry, createStore(firstPathManager).load("device", "package"))
        assertNull(createStore(secondPathManager).load("device", "package"))
        assertTrue(firstPathManager.deploymentCacheDbFile.exists())
        assertEquals(firstPathManager.databaseDir, firstPathManager.deploymentCacheDbFile.parentFile)
        assertEquals("deploy_cache.db", firstPathManager.deploymentCacheDbFile.name)
        assertFalse(firstPathManager.deploymentCacheTempFile.exists())
    }

    @Test
    fun `corrupted cache degrades to cache miss`() {
        val pathManager = JuggPathManager(Files.createTempDirectory("jugg-cache-corrupt").toFile())
        pathManager.deploymentCacheDbFile.parentFile.mkdirs()
        pathManager.deploymentCacheDbFile.writeText("broken")

        assertNull(createStore(pathManager).load("device", "package"))
    }

    @Test
    fun `two runtime stores preserve each others project entries`() {
        val pathManager = JuggPathManager(Files.createTempDirectory("jugg-cache-shared").toFile())
        val first = createStore(pathManager)
        val second = createStore(pathManager)
        val firstEntry = cacheEntry(File(pathManager.projectDir, "first.apk").apply { createNewFile() }.path)
        val secondEntry = cacheEntry(File(pathManager.projectDir, "second.apk").apply { createNewFile() }.path)
        val start = CountDownLatch(1)
        val finished = CountDownLatch(2)

        Thread {
            start.await(5, TimeUnit.SECONDS)
            first.store("first-device", "package", firstEntry)
            finished.countDown()
        }.start()
        Thread {
            start.await(5, TimeUnit.SECONDS)
            second.store("second-device", "package", secondEntry)
            finished.countDown()
        }.start()
        start.countDown()

        assertTrue(finished.await(5, TimeUnit.SECONDS))
        val restored = createStore(pathManager)
        assertEquals(firstEntry, restored.load("first-device", "package"))
        assertEquals(secondEntry, restored.load("second-device", "package"))
    }

    @Test
    fun `missing cached APK affects only its device entry`() {
        val pathManager = JuggPathManager(Files.createTempDirectory("jugg-cache-stale").toFile())
        val staleApk = File(pathManager.projectDir, "stale.apk").apply { createNewFile() }
        val currentApk = File(pathManager.projectDir, "current.apk").apply { createNewFile() }
        val store = createStore(pathManager)
        store.store("old-device", "package", cacheEntry(staleApk.path))
        val currentEntry = cacheEntry(currentApk.path)
        store.store("current-device", "package", currentEntry)
        staleApk.delete()

        val restored = createStore(pathManager)
        assertThrows(FileNotFoundException::class.java) { restored.load("old-device", "package") }
        assertEquals(currentEntry, restored.load("current-device", "package"))
    }

    @Test
    fun `constructing store does not block on held project write lock or claim runtime owner`() {
        val pathManager = JuggPathManager(Files.createTempDirectory("jugg-cache-lazy-init").toFile())
        val standaloneTaskRunner = createTaskRunnerManager(pathManager, "standalone")
        val ideaTaskRunner = createTaskRunnerManager(pathManager, "idea")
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
            JuggDeploymentCacheStore(pathManager.deploymentCacheDbFile, ideaTaskRunner)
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
            "Constructing JuggDeploymentCacheStore should not block on project write lock",
            completedWithoutBlocking,
        )
        assertEquals("standalone", RuntimeOwnerStore(pathManager.runtimeOwnerFile).read()?.runtimeType)
        assertNull(ideaTaskRunner.consumeRuntimeOwnerChange())
    }

    @Test
    fun `read-only cache operations preserve existing runtime owner`() {
        val pathManager = JuggPathManager(Files.createTempDirectory("jugg-cache-read-owner").toFile())
        val standaloneTaskRunner = createTaskRunnerManager(pathManager, "standalone")
        val ideaTaskRunner = createTaskRunnerManager(pathManager, "idea")
        val apkFile = File(pathManager.projectDir, "app.apk").apply { createNewFile() }
        val entry = cacheEntry(apkFile.path)

        JuggDeploymentCacheStore(pathManager.deploymentCacheDbFile, standaloneTaskRunner)
            .store("device", "package", entry)
        assertEquals("standalone", RuntimeOwnerStore(pathManager.runtimeOwnerFile).read()?.runtimeType)

        val ideaStore = JuggDeploymentCacheStore(pathManager.deploymentCacheDbFile, ideaTaskRunner)
        ideaStore.preInit()
        val loaded = ideaStore.load("device", "package")
        val state = ideaStore.currentState()

        assertEquals(entry, loaded)
        assertTrue(state.generation.isNotEmpty())
        assertEquals("standalone", RuntimeOwnerStore(pathManager.runtimeOwnerFile).read()?.runtimeType)
        assertNull(ideaTaskRunner.consumeRuntimeOwnerChange())

        standaloneTaskRunner.runProjectWriteLocked("next standalone run") {}
        assertNull(standaloneTaskRunner.consumeRuntimeOwnerChange())
    }

    private fun createStore(
        pathManager: JuggPathManager,
        runtimeType: String = "idea",
    ): JuggDeploymentCacheStore {
        return JuggDeploymentCacheStore(
            cacheDbFile = pathManager.deploymentCacheDbFile,
            taskRunnerManager = createTaskRunnerManager(pathManager, runtimeType),
        )
    }

    private fun createTaskRunnerManager(
        pathManager: JuggPathManager,
        runtimeType: String = "idea",
    ): TaskRunnerManager {
        return TaskRunnerManager(
            logger = mock<Logger>(),
            deployStateManager = mock<IDeployStateManager>(),
            juggServer = mock<JuggServer>(),
            hostTaskExecutor = object : IHostTaskExecutor {
                override val isOnEdt: Boolean = false

                override fun submit(title: String, cancelText: String, showIndicator: Boolean, action: Runnable) {
                    action.run()
                }
            },
            pathManager = pathManager,
            runtimeType = runtimeType,
            runtimeVersion = "test",
            coroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
        )
    }

    private fun cacheEntry(apkPath: String): JuggDeploymentCacheStore.CacheEntry {
        return JuggDeploymentCacheStore.CacheEntry(
            apkPaths = listOf(apkPath),
            overlayId = JuggDeploymentCacheStore.OverlayId(
                sha = "sha",
                isBaseInstall = false,
                overlayFiles = listOf(JuggDeploymentCacheStore.OverlayFile("classes.dex", 42L)),
            ),
        )
    }
}
