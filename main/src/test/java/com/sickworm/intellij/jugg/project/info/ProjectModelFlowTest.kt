package com.sickworm.intellij.jugg.project.info

import com.sickworm.intellij.jugg.compiler.BuildTarget
import com.sickworm.intellij.jugg.compiler.ICompileContext
import com.sickworm.intellij.jugg.compiler.context.CompileContextManager
import com.sickworm.intellij.jugg.compiler.context.CompileEnvironmentSource
import com.sickworm.intellij.jugg.compiler.custom.CustomCompilerManager
import com.sickworm.intellij.jugg.compiler.isWindows
import com.sickworm.intellij.jugg.deploy.DeployFileManager
import com.sickworm.intellij.jugg.deploy.FullBuildInfo
import com.sickworm.intellij.jugg.deploy.IDeployHistoryManager
import com.sickworm.intellij.jugg.deploy.IDeployStateManager
import com.sickworm.intellij.jugg.mock.TestGlobal
import com.sickworm.intellij.jugg.project.dependency.GradleProjectInfoLocalFetchManager
import com.sickworm.intellij.jugg.project.dependency.IDependencyChangeManager
import com.sickworm.intellij.jugg.project.runtime.ExecutionLockOwner
import com.sickworm.intellij.jugg.project.runtime.IExecutionLockManager
import com.sickworm.intellij.jugg.project.runtime.IHostTaskExecutor
import com.sickworm.intellij.jugg.project.runtime.JuggPathManager
import com.sickworm.intellij.jugg.project.runtime.TaskRunnerManager
import com.sickworm.intellij.jugg.server.JuggServer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import java.io.File
import java.lang.Runnable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/** Verifies project model refresh keeps the shared task and lock boundary. */
class ProjectModelFlowTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun localFetch_submitsProjectTaskBeforeGradleExecution() {
        val pathManager = JuggPathManager(temporaryFolder.newFolder("project"))
        val hostTaskExecutor = RecordingHostTaskExecutor()
        val taskRunnerManager = TaskRunnerManager(
            TestGlobal.logger,
            mock<IDeployStateManager>(),
            mock<JuggServer>(),
            hostTaskExecutor,
            pathManager,
            "test",
            "test",
            CoroutineScope(SupervisorJob() + Dispatchers.Default),
        )
        val compileContextManager = mock<CompileContextManager>()
        val manager = GradleProjectInfoLocalFetchManager(
            pathManager,
            compileContextManager,
            taskRunnerManager,
            mock<IDependencyChangeManager>(),
            mock<IDeployHistoryManager>(),
            CompileEnvironmentSource(null, emptyList()),
            TestGlobal.logger,
        )

        manager.runUpdateIfNeeded(isForce = true)

        assertEquals("Jugg: Update project info from gradle", hostTaskExecutor.title)
        assertFalse(pathManager.initGradleFilePath.exists())
        verify(compileContextManager).ensureInitProjectInfoIfAvailable()
        manager.close()
        taskRunnerManager.dispose()
    }

    @Test
    fun localFetch_withoutGradleSnapshot_runsGradleFetchWithoutUnavailableModelCrash() {
        val projectDir = temporaryFolder.newFolder("missing_snapshot_fetch")
        val pathManager = JuggPathManager(projectDir)
        val marker = File(projectDir, "gradle_fetch_invoked.txt")
        val wrapper = writeStubGradleWrapper(projectDir, marker)
        val hostTaskExecutor = RecordingHostTaskExecutor()
        val taskRunnerManager = TaskRunnerManager(
            TestGlobal.logger,
            mock<IDeployStateManager>(),
            mock<JuggServer>(),
            hostTaskExecutor,
            pathManager,
            "test",
            "test",
            CoroutineScope(SupervisorJob() + Dispatchers.Default),
        )
        val compileContextManager = CompileContextManager(
            pathManager = pathManager,
            projectModelSource = GradleProjectModelSource(pathManager, TestGlobal.logger),
            deployFileManager = mock<DeployFileManager>(),
            deployHistoryManager = mock<IDeployHistoryManager>(),
            customCompilerManager = mock<CustomCompilerManager>(),
            compileEnvironmentSource = CompileEnvironmentSource(null, emptyList()),
            scene = ICompileContext.Scene.IDE,
            logger = TestGlobal.logger,
        )
        val manager = GradleProjectInfoLocalFetchManager(
            pathManager,
            compileContextManager,
            taskRunnerManager,
            mock<IDependencyChangeManager>(),
            mock<IDeployHistoryManager>(),
            CompileEnvironmentSource(null, emptyList()),
            TestGlobal.logger,
        )

        try {
            manager.runUpdateIfNeeded(
                isForce = true,
                specificCompileCommand = "$wrapper :app:assembleDebug",
                shouldWaitForRemoteInit = true,
            )

            assertEquals("Jugg: Update project info from gradle", hostTaskExecutor.title)
            val action = hostTaskExecutor.action
            assertNotNull(action)
            action!!.run()

            assertTrue(pathManager.initGradleFilePath.exists())
            assertTrue("Expected Gradle fetch command to run when snapshot is absent", marker.exists())
        } finally {
            manager.close()
            taskRunnerManager.dispose()
        }
    }

    @Test
    fun localFetch_releasesWaitersAndUpdatingStateWhenLockAcquisitionFails() {
        val pathManager = JuggPathManager(temporaryFolder.newFolder("project-lock-fail"))
        val deployHistoryManager = mock<IDeployHistoryManager>()
        whenever(deployHistoryManager.getFullBuildInfo()).thenReturn(
            FullBuildInfo("./gradlew assembleDebug", BuildTarget.APP, 1L),
        )
        val lockAttempts = AtomicInteger(0)
        val failingThenSucceedingLockManager = object : IExecutionLockManager {
            override fun <T> withProjectLock(command: String, action: () -> T): T {
                if (lockAttempts.incrementAndGet() == 1) {
                    throw InterruptedException("project lock wait interrupted")
                }
                return action()
            }

            override fun <T : Any> tryWithProjectLock(command: String, action: () -> T): T? = action()

            override fun readProjectLockOwner(): ExecutionLockOwner? = null
        }
        val immediateExecutor = object : IHostTaskExecutor {
            override val isOnEdt: Boolean = false
            override fun submit(title: String, cancelText: String, showIndicator: Boolean, action: Runnable) {
                action.run()
            }
        }
        val taskRunnerManager = TaskRunnerManager(
            logger = TestGlobal.logger,
            deployStateManager = mock<IDeployStateManager>(),
            juggServer = mock<JuggServer>(),
            hostTaskExecutor = immediateExecutor,
            executionLockManager = failingThenSucceedingLockManager,
            coroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
        )
        val manager = GradleProjectInfoLocalFetchManager(
            pathManager,
            mock<CompileContextManager>(),
            taskRunnerManager,
            mock<IDependencyChangeManager>(),
            deployHistoryManager,
            CompileEnvironmentSource(null, emptyList()),
            TestGlobal.logger,
        )

        val currentWaitFinished = CountDownLatch(1)
        val remoteWaitFinished = CountDownLatch(1)
        try {
            manager.runUpdateIfNeeded(
                isForce = true,
                specificCompileCommand = "invalid-command",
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
                assertTrue(currentWaitFinished.await(1, TimeUnit.SECONDS))
                assertTrue(remoteWaitFinished.await(1, TimeUnit.SECONDS))
            } finally {
                if (currentWaitFinished.count > 0 || remoteWaitFinished.count > 0) {
                    manager.close()
                }
                currentWaiter.join(1_000)
                remoteWaiter.join(1_000)
            }

            // A subsequent refresh must not stay blocked by a stale isUpdating flag.
            manager.runUpdateIfNeeded(isForce = true, specificCompileCommand = "invalid-command")
            assertEquals(2, lockAttempts.get())
        } finally {
            manager.close()
            taskRunnerManager.dispose()
        }
    }

    private fun writeStubGradleWrapper(projectDir: File, marker: File): String {
        return if (isWindows) {
            File(projectDir, "gradlew.bat").writeText(
                "@echo off\r\necho invoked > \"${marker.absolutePath}\"\r\nexit /b 1\r\n"
            )
            "gradlew.bat"
        } else {
            val script = File(projectDir, "gradlew")
            script.writeText("#!/bin/sh\nprintf '%s\\n' \"\$*\" > \"${marker.absolutePath}\"\nexit 1\n")
            script.setExecutable(true)
            "./gradlew"
        }
    }

    private class RecordingHostTaskExecutor : IHostTaskExecutor {
        override val isOnEdt: Boolean = false
        var title: String? = null
        var action: Runnable? = null

        override fun submit(title: String, cancelText: String, showIndicator: Boolean, action: Runnable) {
            this.title = title
            this.action = action
        }
    }
}
