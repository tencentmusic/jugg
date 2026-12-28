package com.sickworm.intellij.jugg.project.dependency

import com.intellij.openapi.diagnostic.Logger
import com.sickworm.intellij.jugg.compiler.BuildTarget
import com.sickworm.intellij.jugg.compiler.context.CompileContextManager
import com.sickworm.intellij.jugg.compiler.context.CompileEnvironmentSource
import com.sickworm.intellij.jugg.compiler.context.ICompileEnvironmentSource
import com.sickworm.intellij.jugg.compiler.isWindows
import com.sickworm.intellij.jugg.deploy.FullBuildInfo
import com.sickworm.intellij.jugg.deploy.IDeployHistoryManager
import com.sickworm.intellij.jugg.deploy.IDeployStateManager
import com.sickworm.intellij.jugg.gradle.compile.BaseSshCommand
import com.sickworm.intellij.jugg.gradle.compile.CmdExecutor
import com.sickworm.intellij.jugg.project.runtime.IHostTaskExecutor
import com.sickworm.intellij.jugg.project.runtime.JuggPathManager
import com.sickworm.intellij.jugg.project.runtime.TaskRunnerManager
import com.sickworm.intellij.jugg.server.JuggServer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import org.apache.log4j.Level
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class GradleProjectInfoLocalFetchManagerTest {

    @Rule
    @JvmField
    val temporaryFolder = TemporaryFolder()

    @Test
    fun `background Gradle stderr is logged as debug`() {
        val logger = RecordingLogger()
        val manager = GradleProjectInfoLocalFetchManager(
            mock<JuggPathManager>(),
            mock<CompileContextManager>(),
            mock<TaskRunnerManager>(),
            mock<IDependencyChangeManager>(),
            mock<IDeployHistoryManager>(),
            mock<ICompileEnvironmentSource>(),
            logger,
        )
        val command = object : BaseSshCommand() {
            override val baseCommand = "echo background-gradle-error >&2; false"
        }

        try {
            val executor = manager.javaClass.getDeclaredField("cmdExecutor").run {
                isAccessible = true
                get(manager) as CmdExecutor
            }

            executor.invoke(command)

            assertTrue(
                logger.awaitDebug("background-gradle-error", 5_000),
                "Expected stderr debug log in ${logger.debugMessages}",
            )
            Thread.sleep(200)
            assertTrue(logger.warnMessages.isEmpty(), "Unexpected warn logs: ${logger.warnMessages}")
        } finally {
            manager.close()
        }
    }

    @Test
    fun `waitForRemoteInitUpdate only waits for flagged refresh`() {
        val logger = RecordingLogger()
        val taskRunnerManager = mock<TaskRunnerManager>()
        val pathManager = JuggPathManager(temporaryFolder.root)
        pathManager.gradleProjectInfoFile.parentFile.mkdirs()
        pathManager.gradleProjectInfoFile.writeText("{}")
        val deployHistoryManager = mock<IDeployHistoryManager>()
        whenever(deployHistoryManager.getFullBuildInfo()).thenReturn(
            FullBuildInfo("./gradlew assembleDebug", BuildTarget.APP, 1L),
        )
        var updateAction: Runnable? = null
        doAnswer {
            updateAction = it.getArgument(1)
            null
        }.whenever(taskRunnerManager).runTaskSafe(any(), any(), any(), any(), any(), anyOrNull(), any())
        val manager = GradleProjectInfoLocalFetchManager(
            pathManager,
            mock<CompileContextManager>(),
            taskRunnerManager,
            mock<IDependencyChangeManager>(),
            deployHistoryManager,
            mock<ICompileEnvironmentSource>(),
            logger,
        )

        manager.runUpdateIfNeeded(isForce = true, specificCompileCommand = "regular-invalid-command")
        assertTrue(manager.isIncrementalCompileAvailable)
        val regularWaitFinished = CountDownLatch(1)
        thread(isDaemon = true) {
            manager.waitForRemoteInitUpdate()
            regularWaitFinished.countDown()
        }
        assertTrue(regularWaitFinished.await(5, TimeUnit.SECONDS))

        manager.runUpdateIfNeeded(
            isForce = true,
            specificCompileCommand = "remote-invalid-command",
            shouldWaitForRemoteInit = true,
        )

        val waitStarted = CountDownLatch(1)
        val waitFinished = CountDownLatch(1)
        val waitResult = AtomicReference<Boolean>()
        val waiter = thread(isDaemon = true) {
            waitStarted.countDown()
            waitResult.set(manager.waitForRemoteInitUpdate())
            waitFinished.countDown()
        }
        try {
            assertTrue(waitStarted.await(5, TimeUnit.SECONDS))
            assertTrue(
                logger.awaitDebug("waiting for remote compile project info update", 5_000),
                "Expected waiter to enter waitForRemoteInitUpdate; debug=${logger.debugMessages}",
            )
            assertFalse(waitFinished.await(100, TimeUnit.MILLISECONDS))

            updateAction!!.run()
            assertTrue(waitFinished.await(5, TimeUnit.SECONDS))
            assertTrue(waitResult.get())
            verify(taskRunnerManager).runTaskSafe(any(), any(), any(), any(), eq(false), anyOrNull(), eq(true))
            assertTrue(logger.warnMessages.isEmpty(), "Unexpected warn logs: ${logger.warnMessages}")
            assertFalse(
                "finalCompileCommand: regular-invalid-command is not normal gradle command, can not update" in logger.debugMessages,
                "Unexpected regular-invalid-command log in ${logger.debugMessages}",
            )
            assertTrue(
                "finalCompileCommand: remote-invalid-command is not normal gradle command, can not update" in logger.debugMessages,
                "Expected remote-invalid-command log in ${logger.debugMessages}",
            )
        } finally {
            manager.close()
            waiter.join(5_000)
        }
    }

    @Test
    fun `close releases remote init waiter when queued refresh never starts`() {
        val logger = RecordingLogger()
        val taskRunnerManager = mock<TaskRunnerManager>()
        val pathManager = JuggPathManager(temporaryFolder.root)
        val deployHistoryManager = mock<IDeployHistoryManager>()
        whenever(deployHistoryManager.getFullBuildInfo()).thenReturn(
            FullBuildInfo("./gradlew assembleDebug", BuildTarget.APP, 1L),
        )
        val manager = GradleProjectInfoLocalFetchManager(
            pathManager,
            mock<CompileContextManager>(),
            taskRunnerManager,
            mock<IDependencyChangeManager>(),
            deployHistoryManager,
            mock<ICompileEnvironmentSource>(),
            logger,
        )
        manager.runUpdateIfNeeded(
            isForce = true,
            specificCompileCommand = "remote-invalid-command",
            shouldWaitForRemoteInit = true,
        )
        val waitStarted = CountDownLatch(1)
        val waitFinished = CountDownLatch(1)
        val waitResult = AtomicReference<Boolean>()
        val waiter = thread(isDaemon = true) {
            waitStarted.countDown()
            waitResult.set(manager.waitForRemoteInitUpdate())
            waitFinished.countDown()
        }

        try {
            assertTrue(waitStarted.await(5, TimeUnit.SECONDS))
            assertTrue(
                logger.awaitDebug("waiting for remote compile project info update", 5_000),
                "Expected waiter to enter waitForRemoteInitUpdate; debug=${logger.debugMessages}",
            )
            assertFalse(waitFinished.await(100, TimeUnit.MILLISECONDS))

            manager.close()

            assertTrue(waitFinished.await(5, TimeUnit.SECONDS))
            assertFalse(waitResult.get())
        } finally {
            manager.close()
            waiter.join(5_000)
        }
    }

    @Test
    fun `waitForCurrentUpdate waits for regular refresh`() {
        val logger = RecordingLogger()
        val taskRunnerManager = mock<TaskRunnerManager>()
        val pathManager = JuggPathManager(temporaryFolder.root)
        pathManager.gradleProjectInfoFile.parentFile.mkdirs()
        pathManager.gradleProjectInfoFile.writeText("{}")
        val deployHistoryManager = mock<IDeployHistoryManager>()
        whenever(deployHistoryManager.getFullBuildInfo()).thenReturn(
            FullBuildInfo("./gradlew assembleDebug", BuildTarget.APP, 1L),
        )
        var updateAction: Runnable? = null
        doAnswer {
            updateAction = it.getArgument(1)
            null
        }.whenever(taskRunnerManager).runTaskSafe(any(), any(), any(), any(), any(), anyOrNull(), any())
        val manager = GradleProjectInfoLocalFetchManager(
            pathManager,
            mock<CompileContextManager>(),
            taskRunnerManager,
            mock<IDependencyChangeManager>(),
            deployHistoryManager,
            mock<ICompileEnvironmentSource>(),
            logger,
        )

        val waitFinished = CountDownLatch(1)
        var waiter: Thread? = null
        try {
            manager.runUpdateIfNeeded(isForce = true, specificCompileCommand = "invalid-command")
            waiter = thread(isDaemon = true) {
                manager.waitForCurrentUpdate()
                waitFinished.countDown()
            }
            assertTrue(
                logger.awaitDebug("waiting for current project info update", 5_000),
                "Expected waiter to enter waitForCurrentUpdate; debug=${logger.debugMessages}",
            )
            assertFalse(waitFinished.await(100, TimeUnit.MILLISECONDS))

            updateAction!!.run()
            updateAction = null

            assertTrue(waitFinished.await(5, TimeUnit.SECONDS))
        } finally {
            manager.close()
            waiter?.join(5_000)
        }
    }

    @Test
    fun `missing project info remains unavailable for incremental compile until refresh finishes`() {
        val taskRunnerManager = mock<TaskRunnerManager>()
        val pathManager = JuggPathManager(temporaryFolder.root)
        val deployHistoryManager = mock<IDeployHistoryManager>()
        whenever(deployHistoryManager.getFullBuildInfo()).thenReturn(
            FullBuildInfo("./gradlew assembleDebug", BuildTarget.APP, 1L),
        )
        var updateAction: Runnable? = null
        doAnswer {
            updateAction = it.getArgument(1)
            null
        }.whenever(taskRunnerManager).runTaskSafe(any(), any(), any(), any(), any(), anyOrNull(), any())
        val manager = GradleProjectInfoLocalFetchManager(
            pathManager,
            mock<CompileContextManager>(),
            taskRunnerManager,
            mock<IDependencyChangeManager>(),
            deployHistoryManager,
            mock<ICompileEnvironmentSource>(),
            mock<Logger>(),
        )

        try {
            manager.runUpdateIfNeeded(isForce = true, specificCompileCommand = "regular-invalid-command")
            pathManager.gradleProjectInfoFile.parentFile.mkdirs()
            pathManager.gradleProjectInfoFile.writeText("{}")

            assertTrue(manager.isProjectInfoAvailable)
            assertTrue(manager.isRebuildingMissingProjectInfo)
            assertFalse(manager.isIncrementalCompileAvailable)
            verify(taskRunnerManager).runTaskSafe(
                eq("Update project info from gradle"),
                any(),
                eq(true),
                eq(true),
                eq(false),
                anyOrNull(),
                eq(true),
            )

            updateAction!!.run()

            assertFalse(manager.isRebuildingMissingProjectInfo)
            assertTrue(manager.isIncrementalCompileAvailable)
        } finally {
            manager.close()
        }
    }

    @Test
    fun `existing snapshot without full build does not mark missing rebuild`() {
        val taskRunnerManager = mock<TaskRunnerManager>()
        val pathManager = JuggPathManager(temporaryFolder.root)
        pathManager.gradleProjectInfoFile.parentFile.mkdirs()
        pathManager.gradleProjectInfoFile.writeText("{}")
        val deployHistoryManager = mock<IDeployHistoryManager>()
        whenever(deployHistoryManager.getFullBuildInfo()).thenReturn(null)
        val manager = GradleProjectInfoLocalFetchManager(
            pathManager,
            mock<CompileContextManager>(),
            taskRunnerManager,
            mock<IDependencyChangeManager>(),
            deployHistoryManager,
            mock<ICompileEnvironmentSource>(),
            mock<Logger>(),
        )

        try {
            manager.runUpdateIfNeeded(isForce = true, specificCompileCommand = "regular-invalid-command")

            assertTrue(manager.isProjectInfoAvailable)
            assertFalse(manager.isRebuildingMissingProjectInfo)
            assertFalse(manager.isIncrementalCompileAvailable)
        } finally {
            manager.close()
        }
    }

    @Test
    fun `disposed task runner does not latch rebuilding state or block waiters`() {
        val pathManager = JuggPathManager(temporaryFolder.root)
        val deployHistoryManager = mock<IDeployHistoryManager>()
        whenever(deployHistoryManager.getFullBuildInfo()).thenReturn(
            FullBuildInfo("./gradlew assembleDebug", BuildTarget.APP, 1L),
        )
        val taskRunnerManager = createRealTaskRunnerManager(pathManager, immediateHostTaskExecutor())
        taskRunnerManager.dispose()
        val manager = GradleProjectInfoLocalFetchManager(
            pathManager,
            mock<CompileContextManager>(),
            taskRunnerManager,
            mock<IDependencyChangeManager>(),
            deployHistoryManager,
            mock<ICompileEnvironmentSource>(),
            mock<Logger>(),
        )

        val currentWaitFinished = CountDownLatch(1)
        val remoteWaitFinished = CountDownLatch(1)
        try {
            manager.runUpdateIfNeeded(
                isForce = true,
                specificCompileCommand = "./gradlew assembleDebug",
                shouldWaitForRemoteInit = true,
            )

            assertFalse(manager.isRebuildingMissingProjectInfo)
            val currentWaiter = thread(isDaemon = true) {
                manager.waitForCurrentUpdate()
                currentWaitFinished.countDown()
            }
            val remoteWaiter = thread(isDaemon = true) {
                manager.waitForRemoteInitUpdate()
                remoteWaitFinished.countDown()
            }
            try {
                assertTrue(currentWaitFinished.await(5, TimeUnit.SECONDS))
                assertTrue(remoteWaitFinished.await(5, TimeUnit.SECONDS))
            } finally {
                manager.close()
                currentWaiter.join(5_000)
                remoteWaiter.join(5_000)
            }
        } finally {
            manager.close()
        }
    }

    @Test
    fun `task runner disposed after queueing does not latch rebuilding state or block waiters`() {
        val pathManager = JuggPathManager(temporaryFolder.root)
        val deployHistoryManager = mock<IDeployHistoryManager>()
        whenever(deployHistoryManager.getFullBuildInfo()).thenReturn(
            FullBuildInfo("./gradlew assembleDebug", BuildTarget.APP, 1L),
        )
        var queuedAction: Runnable? = null
        val queuedExecutor = object : IHostTaskExecutor {
            override val isOnEdt: Boolean = false
            override fun submit(title: String, cancelText: String, showIndicator: Boolean, action: Runnable) {
                queuedAction = action
            }
        }
        val taskRunnerManager = createRealTaskRunnerManager(pathManager, queuedExecutor)
        val manager = GradleProjectInfoLocalFetchManager(
            pathManager,
            mock<CompileContextManager>(),
            taskRunnerManager,
            mock<IDependencyChangeManager>(),
            deployHistoryManager,
            mock<ICompileEnvironmentSource>(),
            mock<Logger>(),
        )

        val currentWaitFinished = CountDownLatch(1)
        val remoteWaitFinished = CountDownLatch(1)
        try {
            manager.runUpdateIfNeeded(
                isForce = true,
                specificCompileCommand = "./gradlew assembleDebug",
                shouldWaitForRemoteInit = true,
            )
            taskRunnerManager.dispose()
            queuedAction!!.run()

            assertFalse(manager.isRebuildingMissingProjectInfo)
            val currentWaiter = thread(isDaemon = true) {
                manager.waitForCurrentUpdate()
                currentWaitFinished.countDown()
            }
            val remoteWaiter = thread(isDaemon = true) {
                manager.waitForRemoteInitUpdate()
                remoteWaitFinished.countDown()
            }
            try {
                assertTrue(currentWaitFinished.await(5, TimeUnit.SECONDS))
                assertTrue(remoteWaitFinished.await(5, TimeUnit.SECONDS))
            } finally {
                manager.close()
                currentWaiter.join(5_000)
                remoteWaiter.join(5_000)
            }
        } finally {
            manager.close()
            taskRunnerManager.dispose()
        }
    }

    @Test
    fun `close interrupts synchronous local fetch without blocking on update lock`() {
        val projectDir = temporaryFolder.root
        val pathManager = JuggPathManager(projectDir)
        val markerFile = File(projectDir, "gradle_started.marker")
        val pidFile = File(projectDir, "gradle.pid")
        val compileCommand = if (isWindows) {
            val script = File(projectDir, "gradlew.bat")
            script.writeText(
                """
                @echo off
                echo started > "${markerFile.absolutePath}"
                ping -n 30 127.0.0.1 > nul
                """.trimIndent(),
            )
            "gradlew.bat assembleDebug"
        } else {
            val script = File(projectDir, "gradlew")
            script.writeText(
                """
                #!/bin/sh
                echo $$ > "${pidFile.absolutePath}"
                touch "${markerFile.absolutePath}"
                exec sleep 30
                """.trimIndent() + "\n",
            )
            assertTrue(script.setExecutable(true))
            "./gradlew assembleDebug"
        }

        val deployHistoryManager = mock<IDeployHistoryManager>()
        whenever(deployHistoryManager.getFullBuildInfo()).thenReturn(
            FullBuildInfo(compileCommand, BuildTarget.APP, 1L),
        )
        val taskRunnerManager = createRealTaskRunnerManager(pathManager, immediateHostTaskExecutor())
        val envSource = CompileEnvironmentSource(
            androidHome = null,
            compileEnv = System.getenv().map { (key, value) -> "$key=$value" },
        )
        val logger = RecordingLogger()
        val manager = GradleProjectInfoLocalFetchManager(
            pathManager,
            mock<CompileContextManager>(),
            taskRunnerManager,
            mock<IDependencyChangeManager>(),
            deployHistoryManager,
            envSource,
            logger,
        )

        val updateFinished = CountDownLatch(1)
        val updateThread = thread(isDaemon = true, name = "sync-local-fetch") {
            try {
                manager.runUpdateIfNeeded(isForce = true, specificCompileCommand = compileCommand)
            } finally {
                updateFinished.countDown()
            }
        }
        val closeFinished = CountDownLatch(1)
        var closeThread: Thread? = null
        try {
            val deadline = System.currentTimeMillis() + 15_000L
            while (!markerFile.exists() && updateFinished.count > 0 && System.currentTimeMillis() < deadline) {
                Thread.sleep(20)
            }
            assertTrue(
                markerFile.exists(),
                "Expected fake gradlew script to start (updateFinished=${updateFinished.count == 0L}, " +
                    "warn=${logger.warnMessages}, debug=${logger.debugMessages})",
            )

            closeThread = thread(isDaemon = true, name = "close-local-fetch") {
                try {
                    manager.close()
                } finally {
                    closeFinished.countDown()
                }
            }
            assertTrue(closeFinished.await(5, TimeUnit.SECONDS), "close() blocked on runUpdateIfNeeded monitor")
            assertTrue(updateFinished.await(5, TimeUnit.SECONDS), "runUpdateIfNeeded did not stop after close()")
            assertFalse(manager.isRebuildingMissingProjectInfo)
        } finally {
            // Close before joining so any still-running fake gradlew process is interrupted immediately.
            manager.close()
            if (updateThread.isAlive && pidFile.exists()) {
                pidFile.readText().trim().toLongOrNull()?.let { pid ->
                    ProcessHandle.of(pid).ifPresent { it.destroyForcibly() }
                }
            }
            closeThread?.join(5_000)
            updateThread.join(5_000)
            taskRunnerManager.dispose()
        }
    }

    private class RecordingLogger : Logger() {
        private val lock = Object()
        val debugMessages = CopyOnWriteArrayList<String>()
        val warnMessages = CopyOnWriteArrayList<String>()

        override fun isDebugEnabled(): Boolean = true

        override fun debug(message: String) {
            recordDebug(message)
        }

        override fun debug(t: Throwable?) = Unit

        override fun debug(message: String, t: Throwable?) {
            recordDebug(message)
        }

        override fun info(message: String) = Unit

        override fun info(message: String, t: Throwable?) = Unit

        override fun warn(message: String, t: Throwable?) {
            warnMessages.add(if (t != null) "$message: $t" else message)
        }

        override fun error(message: String, t: Throwable?, vararg details: String?) = Unit

        @Suppress("UnstableApiUsage")
        override fun setLevel(level: Level) = Unit

        fun awaitDebug(expected: String, timeoutMs: Long): Boolean {
            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
            synchronized(lock) {
                while (expected !in debugMessages) {
                    val remainingNs = deadline - System.nanoTime()
                    if (remainingNs <= 0L) {
                        return false
                    }
                    val waitMs = remainingNs / 1_000_000L
                    val waitNs = (remainingNs % 1_000_000L).toInt()
                    lock.wait(waitMs, waitNs)
                }
                return true
            }
        }

        private fun recordDebug(message: String) {
            synchronized(lock) {
                debugMessages.add(message)
                lock.notifyAll()
            }
        }
    }

    private fun createRealTaskRunnerManager(
        pathManager: JuggPathManager,
        hostTaskExecutor: IHostTaskExecutor,
    ): TaskRunnerManager {
        return TaskRunnerManager(
            logger = mock<Logger>(),
            deployStateManager = mock<IDeployStateManager>(),
            juggServer = mock<JuggServer>(),
            hostTaskExecutor = hostTaskExecutor,
            pathManager = pathManager,
            runtimeType = "standalone",
            runtimeVersion = "test",
            coroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
        )
    }

    private fun immediateHostTaskExecutor(): IHostTaskExecutor = object : IHostTaskExecutor {
        override val isOnEdt: Boolean = false
        override fun submit(title: String, cancelText: String, showIndicator: Boolean, action: Runnable) {
            action.run()
        }
    }
}
