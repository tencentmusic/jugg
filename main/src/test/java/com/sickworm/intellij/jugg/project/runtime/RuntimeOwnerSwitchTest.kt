package com.sickworm.intellij.jugg.project.runtime

import com.sickworm.intellij.jugg.mock.SettingsFileRule
import com.intellij.openapi.diagnostic.Logger
import com.sickworm.intellij.jugg.deploy.IDeployStateManager
import com.sickworm.intellij.jugg.ide.bean.JuggSettings
import com.sickworm.intellij.jugg.server.JuggServer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mockito.kotlin.mock
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RuntimeOwnerSwitchTest {
    @get:Rule
    val settingsFileRule = SettingsFileRule()

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun `project write persists owner and reports runtime switch`() {
        val pathManager = JuggPathManager(temporaryFolder.newFolder("project"))
        val ideaManager = createManager(pathManager, "idea", "4.0")
        val standaloneManager = createManager(pathManager, "standalone", "4.0")

        ideaManager.runProjectWriteLocked("initialize idea") {}
        assertNull(ideaManager.consumeRuntimeOwnerChange())

        standaloneManager.runProjectWriteLocked("initialize standalone") {}

        val change = standaloneManager.consumeRuntimeOwnerChange()
        assertEquals("idea", change?.previousOwner?.runtimeType)
        assertEquals("standalone", change?.currentOwner?.runtimeType)
        assertEquals("standalone", RuntimeOwnerStore(pathManager.runtimeOwnerFile).read()?.runtimeType)
    }

    @Test
    fun `project write replaces corrupt runtime owner metadata`() {
        val pathManager = JuggPathManager(temporaryFolder.newFolder("project"))
        pathManager.runtimeOwnerFile.parentFile.mkdirs()
        pathManager.runtimeOwnerFile.writeText("{")
        val manager = createManager(pathManager, "standalone", "4.0")

        manager.runProjectWriteLocked("initialize standalone") {}

        assertEquals("standalone", RuntimeOwnerStore(pathManager.runtimeOwnerFile).read()?.runtimeType)
        assertNull(manager.consumeRuntimeOwnerChange())
    }

    @Test
    fun `runtime switch reloads shared settings`() {
        val pathManager = JuggPathManager(temporaryFolder.newFolder("project"))
        val settingsFile = JuggGlobalPathManager.settingsFile
        val ideaManager = createManager(pathManager, "idea", "4.0")
        val standaloneManager = createManager(pathManager, "standalone", "4.0")

        settingsFile.writeText("""{"compileOnSave":false}""")
        assertFalse(JuggSettings.compileOnSave)
        ideaManager.runProjectWriteLocked("initialize idea") {}

        settingsFile.writeText("""{"compileOnSave":true}""")
        standaloneManager.runProjectWriteLocked("initialize standalone") {}

        assertTrue(JuggSettings.compileOnSave)
    }

    @Test
    fun `background project write without owner claim preserves existing runtime owner`() = runBlocking {
        val pathManager = JuggPathManager(temporaryFolder.newFolder("project"))
        val ideaManager = createManager(pathManager, "idea", "4.0")
        val standaloneManager = createManager(pathManager, "standalone", "4.0")

        ideaManager.runProjectWriteLocked("initialize idea") {}
        var executed = false
        standaloneManager.runBackgroundSafe(
            jobName = "DeployFileManager#updateSourceFiles",
            isProjectWrite = true,
            claimRuntimeOwner = false,
        ) {
            executed = true
        }.join()

        assertTrue(executed)
        assertEquals("idea", RuntimeOwnerStore(pathManager.runtimeOwnerFile).read()?.runtimeType)
        assertNull(standaloneManager.consumeRuntimeOwnerChange())

        ideaManager.runProjectWriteLocked("next idea run") {}
        assertNull(ideaManager.consumeRuntimeOwnerChange())
    }

    @Test
    fun `project write locked without owner claim preserves existing runtime owner`() {
        val pathManager = JuggPathManager(temporaryFolder.newFolder("project"))
        val ideaManager = createManager(pathManager, "idea", "4.0")
        val standaloneManager = createManager(pathManager, "standalone", "4.0")

        standaloneManager.runProjectWriteLocked("initialize standalone") {}
        var executed = false
        ideaManager.runProjectWriteLocked("Read deployment cache state", claimRuntimeOwner = false) {
            executed = true
        }

        assertTrue(executed)
        assertEquals("standalone", RuntimeOwnerStore(pathManager.runtimeOwnerFile).read()?.runtimeType)
        assertNull(ideaManager.consumeRuntimeOwnerChange())

        standaloneManager.runProjectWriteLocked("next standalone run") {}
        assertNull(standaloneManager.consumeRuntimeOwnerChange())
    }

    @Test
    fun `task safe blocking project write without owner claim preserves existing runtime owner`() {
        val pathManager = JuggPathManager(temporaryFolder.newFolder("project"))
        val ideaManager = createManager(pathManager, "idea", "4.0")
        val standaloneManager = createManager(pathManager, "standalone", "4.0")

        ideaManager.runProjectWriteLocked("initialize idea") {}
        var executed = false
        standaloneManager.runTaskSafe(
            jobName = "Checking changed files",
            action = Runnable { executed = true },
            isProjectWrite = true,
            isBlockIncrementalCompile = true,
            claimRuntimeOwner = false,
        )

        assertTrue(executed)
        assertEquals("idea", RuntimeOwnerStore(pathManager.runtimeOwnerFile).read()?.runtimeType)
        assertNull(standaloneManager.consumeRuntimeOwnerChange())

        ideaManager.runProjectWriteLocked("next idea run") {}
        assertNull(ideaManager.consumeRuntimeOwnerChange())
    }

    @Test
    fun `task safe non-blocking project write without owner claim preserves existing runtime owner`() {
        val pathManager = JuggPathManager(temporaryFolder.newFolder("project"))
        val ideaManager = createManager(pathManager, "idea", "4.0")
        val standaloneManager = createManager(pathManager, "standalone", "4.0")

        ideaManager.runProjectWriteLocked("initialize idea") {}
        var executed = false
        standaloneManager.runTaskSafe(
            jobName = "Passive non-blocking task",
            action = Runnable { executed = true },
            isProjectWrite = true,
            isBlockIncrementalCompile = false,
            claimRuntimeOwner = false,
        )

        assertTrue(executed)
        assertEquals("idea", RuntimeOwnerStore(pathManager.runtimeOwnerFile).read()?.runtimeType)
        assertNull(standaloneManager.consumeRuntimeOwnerChange())

        ideaManager.runProjectWriteLocked("next idea run") {}
        assertNull(ideaManager.consumeRuntimeOwnerChange())
    }

    private fun createManager(pathManager: JuggPathManager, runtimeType: String, runtimeVersion: String): TaskRunnerManager {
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
            runtimeVersion = runtimeVersion,
            coroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default),
        )
    }
}
