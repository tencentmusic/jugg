package com.sickworm.intellij.jugg.gradle.compile

import com.intellij.openapi.diagnostic.Logger
import com.sickworm.intellij.jugg.ide.bean.JuggGradleCompileOptions
import com.sickworm.intellij.jugg.ide.bean.SyncMode
import com.sickworm.intellij.jugg.project.runtime.LocalClasspathStoragePathManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class RemoteBuildTargetLockTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private val logger = Logger.getInstance("RemoteBuildTargetLockTest")

    @Test
    fun `serializes same remote target key, allows distinct targets concurrently, and honors cancellation`() {
        val locksDir = temporaryFolder.newFolder("locks")
        val sameKey = RemoteBuildTargetLock.computeLockKey("root", "10.0.0.1", 36000, "/data/remote/android/")
        val sameKeyNoSlash = RemoteBuildTargetLock.computeLockKey("root", "10.0.0.1", 36000, "/data/remote/android")
        val otherKey = RemoteBuildTargetLock.computeLockKey("root", "10.0.0.1", 36000, "/data/remote/other")
        assertEquals(sameKey, sameKeyNoSlash)

        val holderEntered = CountDownLatch(1)
        val releaseHolder = CountDownLatch(1)
        val secondStartedWaiting = CountDownLatch(1)
        val canceledWaiting = CountDownLatch(1)
        val activeOnSameKey = AtomicInteger(0)
        val maxConcurrentOnSameKey = AtomicInteger(0)
        val distinctRanInParallel = AtomicBoolean(false)
        val cancelFlag = AtomicBoolean(false)

        val t1 = Thread {
            RemoteBuildTargetLock.withLockByKey(sameKey, "10.0.0.1:/data/remote/android", { false }, logger, locksDir) {
                val now = activeOnSameKey.incrementAndGet()
                maxConcurrentOnSameKey.accumulateAndGet(now, Math::max)
                holderEntered.countDown()
                assertTrue(releaseHolder.await(10, TimeUnit.SECONDS))
                activeOnSameKey.decrementAndGet()
            }
        }.apply { start() }

        assertTrue(holderEntered.await(5, TimeUnit.SECONDS))

        // Distinct remote path must run concurrently without blocking on sameKey.
        val tDistinct = Thread {
            RemoteBuildTargetLock.withLockByKey(otherKey, "10.0.0.1:/data/remote/other", { false }, logger, locksDir) {
                distinctRanInParallel.set(true)
            }
        }.apply { start() }
        tDistinct.join(5000)
        assertTrue("Distinct remote directory should not block", distinctRanInParallel.get())

        // Waiting caller honors cancellation cleanly.
        var canceledResult: String? = "not-set"
        val tCancel = Thread {
            canceledResult = RemoteBuildTargetLock.withLockByKey(
                lockKey = sameKey,
                targetDescription = "10.0.0.1:/data/remote/android",
                isCanceled = { cancelFlag.get() },
                logger = logger,
                locksDir = locksDir,
                onWaiting = { canceledWaiting.countDown() },
            ) { "should-not-run" }
        }.apply { start() }
        assertTrue(canceledWaiting.await(5, TimeUnit.SECONDS))
        cancelFlag.set(true)
        tCancel.join(5000)
        assertNull("Canceled waiter should return null", canceledResult)

        // Second caller on sameKey waits until t1 finishes, never overlapping.
        var t2Ran = false
        val t2 = Thread {
            RemoteBuildTargetLock.withLockByKey(
                lockKey = sameKey,
                targetDescription = "10.0.0.1:/data/remote/android",
                isCanceled = { false },
                logger = logger,
                locksDir = locksDir,
                onWaiting = { secondStartedWaiting.countDown() },
            ) {
                val now = activeOnSameKey.incrementAndGet()
                maxConcurrentOnSameKey.accumulateAndGet(now, Math::max)
                t2Ran = true
                activeOnSameKey.decrementAndGet()
            }
        }.apply { start() }

        assertTrue(secondStartedWaiting.await(5, TimeUnit.SECONDS))
        releaseHolder.countDown()
        t1.join(5000)
        t2.join(5000)

        assertTrue(t2Ran)
        assertEquals(1, maxConcurrentOnSameKey.get())
    }

    @Test
    fun `isSyncAllProjects serializes against rsync_simple child while distinct projects run concurrently and lease releases cross-thread`() {
        val locksDir = temporaryFolder.newFolder("locks-hierarchy")
        val workspaceA = temporaryFolder.newFolder("wsA")
        val projA = File(workspaceA, "android").apply { mkdirs() }
        val projOther = File(workspaceA, "other").apply { mkdirs() }

        val simpleA = remoteOptions(projA, workspaceA, SyncMode.RSYNC_SIMPLE, isSyncAllProjects = false)
        val simpleOther = remoteOptions(projOther, workspaceA, SyncMode.RSYNC_SIMPLE, isSyncAllProjects = false)
        val syncAll = remoteOptions(projA, workspaceA, SyncMode.RSYNC, isSyncAllProjects = true)

        assertEquals(2, RemoteBuildTargetLock.resolveLockSpecs(simpleA).size)
        assertTrue(RemoteBuildTargetLock.resolveLockSpecs(simpleA).first().shared)
        assertEquals(1, RemoteBuildTargetLock.resolveLockSpecs(syncAll).size)
        assertTrue(!RemoteBuildTargetLock.resolveLockSpecs(syncAll).first().shared)

        // Acquire simpleA lease on thread 1, verify simpleOther runs concurrently, syncAll blocks until thread 2 releases lease.
        val leaseRef = AtomicReference<RemoteBuildTargetLock.Lease?>(null)
        val acquiredA = CountDownLatch(1)
        val tAcquire = Thread {
            leaseRef.set(RemoteBuildTargetLock.acquire(simpleA, { false }, logger, locksDir))
            acquiredA.countDown()
        }.apply { start() }
        assertTrue(acquiredA.await(5, TimeUnit.SECONDS))
        tAcquire.join(5000)
        assertNotNull(leaseRef.get())

        val otherCompleted = AtomicBoolean(false)
        val tOther = Thread {
            RemoteBuildTargetLock.withLock(simpleOther, { false }, logger, locksDir) {
                otherCompleted.set(true)
            }
        }.apply { start() }
        tOther.join(5000)
        assertTrue("Distinct project under same remoteSyncPath must run concurrently", otherCompleted.get())

        val syncAllWaiting = CountDownLatch(1)
        val syncAllCompleted = AtomicBoolean(false)
        val tSyncAll = Thread {
            RemoteBuildTargetLock.withLock(
                options = syncAll,
                isCanceled = { false },
                logger = logger,
                locksDir = locksDir,
                onWaiting = { syncAllWaiting.countDown() },
            ) {
                syncAllCompleted.set(true)
            }
        }.apply { start() }
        assertTrue("isSyncAllProjects must wait for project-scoped lock", syncAllWaiting.await(5, TimeUnit.SECONDS))
        assertTrue(!syncAllCompleted.get())

        // Release simpleA lease from a DIFFERENT thread (mirroring IDEA async post-compile init).
        val tRelease = Thread { leaseRef.get()!!.close() }.apply { start() }
        tRelease.join(5000)
        tSyncAll.join(5000)
        assertTrue("isSyncAllProjects must proceed once child lease is released cross-thread", syncAllCompleted.get())
    }

    private fun remoteOptions(
        projectDir: File,
        syncRoot: File,
        syncMode: SyncMode,
        isSyncAllProjects: Boolean,
    ): JuggGradleCompileOptions {
        return JuggGradleCompileOptions(
            isRemoteCompile = true,
            projectRootPath = projectDir.absolutePath,
            compileCommand = "./gradlew :app:assembleDebug",
            outputApkName = "app-debug.apk",
            initGradleFilePath = File(projectDir, "build/jugg/init.gradle").absolutePath,
            remoteSshIp = "10.0.0.2",
            remoteSshPort = 36000,
            remoteSshUser = "builder",
            remoteSshPassword = "",
            remoteSyncPath = "/data/remote",
            isSyncAllProjects = isSyncAllProjects,
            syncMode = syncMode,
            localToRemoteSyncPath = syncRoot.absolutePath,
            remoteToLocalSyncPath = File(syncRoot, "out").absolutePath,
            localToRemoteIftConfigName = "",
            remoteToLocalIftConfigName = "",
            localClasspathStoragePath = LocalClasspathStoragePathManager(File(projectDir, "build/jugg")),
            httpProxyIp = "",
            httpProxyPort = 0,
            environmentVariables = "",
        )
    }
}
