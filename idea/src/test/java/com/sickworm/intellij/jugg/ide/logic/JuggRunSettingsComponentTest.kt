package com.sickworm.intellij.jugg.ide.logic

import com.intellij.execution.RunManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.diagnostic.DefaultLogger
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowManager
import com.intellij.ui.SimpleColoredComponent
import com.intellij.ui.components.ActionLink
import com.intellij.ui.components.JBCheckBox
import com.intellij.ui.components.JBList
import com.intellij.ui.components.JBTabbedPane
import com.intellij.ui.components.JBTextField
import com.intellij.ui.content.Content
import com.intellij.ui.content.ContentManager
import com.sickworm.intellij.jugg.JuggManager
import com.sickworm.intellij.jugg.deploy.DeployFileManager
import com.sickworm.intellij.jugg.deploy.IDeployHistoryManager
import com.sickworm.intellij.jugg.deploy.IDeployTargetManager
import com.sickworm.intellij.jugg.ide.JuggRunConfigurationOptions
import com.sickworm.intellij.jugg.ide.JuggConfigurationType
import com.sickworm.intellij.jugg.ide.JuggRunConfiguration
import com.sickworm.intellij.jugg.ide.JuggSettingsEditor
import com.sickworm.intellij.jugg.ide.JuggRunSettingsComponentWrapper
import com.sickworm.intellij.jugg.ide.JuggControlPanelHost
import com.sickworm.intellij.jugg.ide.bean.SyncMode
import com.sickworm.intellij.jugg.ide.bean.JuggSettings
import com.sickworm.intellij.jugg.ide.controlpanel.JuggControlPanelModel
import com.sickworm.intellij.jugg.ide.controlpanel.JuggEvent
import com.sickworm.intellij.jugg.deploy.run.JuggDeployData
import com.sickworm.intellij.jugg.ide.ui.JuggControlPanel
import com.sickworm.intellij.jugg.ide.ui.JuggControlPanelController
import com.sickworm.intellij.jugg.ide.ui.MockJuggControlPanelModel
import com.sickworm.intellij.jugg.logger.ITestStdoutLogger
import com.sickworm.intellij.jugg.mock.TestGlobal
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import com.sickworm.intellij.jugg.mock.withIsolatedJuggTestStorage
import com.sickworm.intellij.jugg.platform.IPlatformApi
import com.sickworm.intellij.jugg.platform.PlatformApi
import org.junit.Test
import org.mockito.AdditionalAnswers.delegatesTo
import org.mockito.Mockito
import java.awt.Component
import java.awt.Container
import java.awt.GridLayout
import javax.swing.BoxLayout
import javax.swing.JComponent
import javax.swing.JCheckBox
import javax.swing.JComboBox
import javax.swing.JLabel
import javax.swing.JPanel
import javax.swing.JRootPane
import javax.swing.JTabbedPane
import javax.swing.JTextField
import javax.swing.SwingUtilities

private typealias JuggPanelContext = JuggControlPanelModel.Context
private typealias JuggEventCategory = JuggEvent.Category
private typealias JuggEventLevel = JuggEvent.Level
private typealias JuggEventPhase = JuggEvent.Phase
private typealias JuggEventSource = JuggEvent.Source
private typealias JuggEventStatus = JuggEvent.Status

class JuggRunSettingsComponentTest {

    @Test
    fun `switching configurations in settings editor should preserve each build target`() {
        TestGlobal.init()
        SwingUtilities.invokeAndWait {
            val project = Mockito.mock(Project::class.java)
            val factory = JuggConfigurationType.getInstance().configurationFactories.first()
            val targets = linkedMapOf(
                "jugg:app" to "app",
                "jugg:skin" to "skin",
                "jugg:app:debug" to "app",
            )
            val configurations = targets.map { (name, module) ->
                JuggRunConfiguration(project, factory, name).apply {
                    state!!.compileCommand = "./gradlew :$module:assembleDebug"
                    state!!.outputApkName = "$module/build/outputs/apk/debug/*.apk"
                }
            }
            val editor = JuggSettingsEditor()
            (editor.component as JuggRunSettingsComponentWrapper).setImpl(JuggRunSettingsComponent())
            try {
                (configurations + configurations.reversed()).forEach { configuration ->
                    val editable = configuration.clone() as JuggRunConfiguration
                    editor.resetFrom(editable)
                    editor.applyTo(editable)
                    configuration.loadState(editable.state!!)
                }
                configurations.forEach { saved ->
                    val module = targets.getValue(saved.name)
                    assertEquals("./gradlew :$module:assembleDebug", saved.state!!.compileCommand)
                    assertEquals("$module/build/outputs/apk/debug/*.apk", saved.state!!.outputApkName)
                }
            } finally {
                com.intellij.openapi.util.Disposer.dispose(editor)
            }
        }
    }

    @Test
    fun `control panel exposes expected sections and actions`() {
        TestGlobal.init()
        val panel = createPanel()
        SwingUtilities.invokeAndWait {}
        val tabs = findComponent<JBTabbedPane>(panel)
        val quickActions = findNamedComponent<JPanel>(panel, "quickActions")
        val sectionNames = descendants(panel)
            .filterIsInstance<JPanel>()
            .mapNotNull { it.name }
            .filter { it.startsWith("section.") }
            .toList()
        val settingGroupNames = descendants(panel)
            .filterIsInstance<JPanel>()
            .mapNotNull { it.name }
            .filter { it.startsWith("settings.group.") }
            .toList()
        val quickActionGroups = quickActions!!.components.map { group ->
            descendants(group).filterIsInstance<JLabel>().first().text to
                    descendants(group).filterIsInstance<ActionLink>().mapNotNull { it.text }.toList()
        }
        val actionTexts = descendants(panel).filterIsInstance<ActionLink>().mapNotNull { it.text }.toSet()

        assertNotNull(tabs)
        assertEquals(listOf("Overview", "Logs", "Settings"), (0 until tabs!!.tabCount).map(tabs::getTitleAt))
        assertEquals(listOf(
            "section.currentTask",
            "section.changedFiles",
            "section.quickActions",
            "section.session",
            "section.recentRuns",
        ), sectionNames)
        assertTrue(quickActions.layout is GridLayout)
        val quickActionsLayout = quickActions.layout as GridLayout
        assertEquals(3, quickActionsLayout.columns)
        assertEquals(3, quickActions.componentCount)
        assertEquals(listOf(
            "Build" to listOf("Fallback to Gradle", "Clear Jugg build", "Exec remote CMD"),
            "Device" to listOf("Restart app", "Clear app data"),
            "Jugg plugin" to listOf("Ask AI", "Report issue", "Check updates", "Install CLI & skill"),
        ), quickActionGroups)
        assertEquals(listOf(
            "settings.group.runBehavior",
            "settings.group.deployment",
            "settings.group.compiler",
            "settings.group.integrations",
            "settings.group.advanced",
        ), settingGroupNames)
        val settingCheckboxes = settingGroupNames.sumOf { groupName ->
            descendants(findNamedComponent<JPanel>(panel, groupName)!!).filterIsInstance<JBCheckBox>().count()
        }
        val settingRows = settingGroupNames.flatMap { groupName ->
            descendants(findNamedComponent<JPanel>(panel, groupName)!!).mapNotNull { it.name }.toList()
        }
        assertEquals(10, settingCheckboxes)
        assertTrue(settingRows.containsAll(listOf(
            "Install CLI and agent skills Install the Jugg CLI, agent skills, hooks, and required permissions.",
            "Check Jugg updates Check whether a newer Jugg plugin is available.",
            "Set custom server URL Configure the server used by Jugg services.",
            "Clear Jugg build Delete Jugg project build data and reinitialize the project.",
            "Mark as project synced and re-init compiler Reload project information without running Gradle sync.",
            "Mark as Gradle compiled and re-init compiler Reuse the selected Jugg configuration outputs without building.",
        )))
        assertNotNull(findNamedComponent<JComponent>(panel, "logs.source"))
        assertNotNull(findNamedComponent<JComponent>(panel, "logs.level"))
        assertNotNull(findNamedComponent<JBList<*>>(panel, "logs.events"))
        val changedFiles = findNamedComponent<JPanel>(panel, "section.changedFiles")!!
        assertTrue(descendants(changedFiles).filterIsInstance<JLabel>().any { it.text == "No pending changes" })
        assertNotNull(findNamedComponent<JBList<*>>(panel, "overview.recentRunsList"))
        assertTrue(actionTexts.containsAll(listOf(
            "Fallback to Gradle", "Clear Jugg build", "Exec remote CMD", "Restart app", "Clear app data",
            "Report issue", "Check updates", "Install CLI & skill", "Install…", "Check now", "Clear…",
        )))
        assertTrue("More…" !in actionTexts)
    }

    @Test
    fun `running task disables build and clear data actions while keeping restart and jugg plugin enabled`() {
        TestGlobal.init()
        val mockModel = MockJuggControlPanelModel().apply {
            load(MockJuggControlPanelModel.Scenario.RUNNING)
        }
        val panel = createPanel(model = mockModel.model)
        javax.swing.SwingUtilities.invokeAndWait {}
        val quickActions = findNamedComponent<JPanel>(panel, "quickActions")!!
        val enabledByGroup = quickActions.components.associate { group ->
            val title = descendants(group).filterIsInstance<JLabel>().first().text
            val states = descendants(group).filterIsInstance<ActionLink>().associate {
                assertTrue("${it.text} should remain visible while disabled", it.isVisible)
                it.text to it.isEnabled
            }
            title to states
        }
        assertEquals(mapOf(
            "Fallback to Gradle" to false,
            "Clear Jugg build" to false,
            "Exec remote CMD" to false,
        ), enabledByGroup["Build"])
        assertEquals(mapOf(
            "Restart app" to true,
            "Clear app data" to false,
        ), enabledByGroup["Device"])
        assertEquals(mapOf(
            "Ask AI" to true,
            "Report issue" to true,
            "Check updates" to true,
            "Install CLI & skill" to true,
        ), enabledByGroup["Jugg plugin"])
    }

    @Test
    fun `more options should apply and close run configuration before opening settings`() {
        TestGlobal.init()
        val project = mockProject()
        val panel = createPanel(project)
        val tabs = findComponent<JTabbedPane>(panel)!!
        val content = Mockito.mock(Content::class.java)
        val contentManager = Mockito.mock(ContentManager::class.java)
        val toolWindow = Mockito.mock(ToolWindow::class.java)
        val toolWindowManager = Mockito.mock(ToolWindowManager::class.java)
        Mockito.`when`(content.component).thenReturn(panel)
        Mockito.`when`(contentManager.contents).thenReturn(arrayOf(content))
        Mockito.`when`(toolWindow.contentManager).thenReturn(contentManager)
        Mockito.`when`(toolWindowManager.getToolWindow("Jugg Running Panel")).thenReturn(toolWindow)
        Mockito.doReturn(toolWindowManager).`when`(project).getService(ToolWindowManager::class.java)

        val component = JuggRunSettingsComponent()
        component.initUpload(project)
        var defaultActionInvoked = false
        JRootPane().apply {
            defaultButton = javax.swing.JButton().apply {
                addActionListener { defaultActionInvoked = true }
            }
            contentPane = JPanel().apply { add(component) }
        }
        val link = readPrivateField<ActionLink>(component, "openControlPanelLink")
        link.doClick()
        javax.swing.SwingUtilities.invokeAndWait {}

        assertTrue(defaultActionInvoked)
        assertEquals("More options", link.text)
        assertEquals(2, tabs.selectedIndex)
    }

    @Test
    fun `custom APK install script panel should only show when enabled`() {
        TestGlobal.init()
        val component = JuggRunSettingsComponent()
        val checkbox = descendants(component).filterIsInstance<JCheckBox>()
            .single { it.text == "Enable custom APK install script" }
        val scriptPanel = readPrivateField<JPanel>(component, "customApkInstallScriptPanel")
        val compileCommandTextField = readPrivateField<JTextField>(component, "compileCommandTextField")
        val scriptTextField = descendants(scriptPanel).filterIsInstance<JBTextField>().single()

        assertFalse(checkbox.isSelected)
        assertFalse(scriptPanel.isVisible)
        assertEquals(compileCommandTextField.preferredSize.height, scriptTextField.preferredSize.height)
        assertEquals(compileCommandTextField.insets, scriptTextField.insets)

        checkbox.doClick()
        scriptTextField.text = "./scripts/install-system-app.sh"
        val options = JuggRunConfigurationOptions()
        component.updateJuggRunConfigurationOptions(options)

        assertTrue(scriptPanel.isVisible)
        assertTrue(options.enableCustomApkInstallScript)
        assertEquals(scriptTextField.text, options.customApkInstallScript)
    }

    @Test
    fun `custom APK sign script panel should only show when enabled`() {
        TestGlobal.init()
        val component = JuggRunSettingsComponent()
        val checkbox = descendants(component).filterIsInstance<JCheckBox>()
            .single { it.text == "Enable custom APK sign script" }
        val scriptPanel = readPrivateField<JPanel>(component, "customApkSignScriptPanel")
        val compileCommandTextField = readPrivateField<JTextField>(component, "compileCommandTextField")
        val scriptTextField = descendants(scriptPanel).filterIsInstance<JBTextField>().single()

        assertFalse(checkbox.isSelected)
        assertFalse(scriptPanel.isVisible)
        assertEquals(compileCommandTextField.preferredSize.height, scriptTextField.preferredSize.height)

        checkbox.doClick()
        scriptTextField.text = "./scripts/sign-system-apk.sh"
        val options = JuggRunConfigurationOptions()
        component.updateJuggRunConfigurationOptions(options)

        assertTrue(scriptPanel.isVisible)
        assertTrue(options.enableCustomApkSignScript)
        assertEquals(scriptTextField.text, options.customApkSignScript)
    }

    @Test
    fun `custom APK sign script should round trip through run configuration state`() {
        TestGlobal.init()
        val component = JuggRunSettingsComponent()
        component.updateUi(JuggRunConfigurationOptions().apply {
            enableCustomApkSignScript = true
            customApkSignScript = "./scripts/sign-system-apk.sh --server production"
        }, "jugg:test")

        val checkbox = descendants(component).filterIsInstance<JCheckBox>()
            .single { it.text == "Enable custom APK sign script" }
        val scriptPanel = readPrivateField<JPanel>(component, "customApkSignScriptPanel")
        val scriptTextField = descendants(scriptPanel).filterIsInstance<JBTextField>().single()

        assertTrue(checkbox.isSelected)
        assertTrue(scriptPanel.isVisible)
        assertEquals("./scripts/sign-system-apk.sh --server production", scriptTextField.text)

        val options = JuggRunConfigurationOptions()
        component.updateJuggRunConfigurationOptions(options)

        assertTrue(options.enableCustomApkSignScript)
        assertEquals("./scripts/sign-system-apk.sh --server production", options.customApkSignScript)
    }

    @Test
    fun `control panel should not expose global compat deploy setting`() {
        TestGlobal.init()
        val panel = createPanel()

        assertFalse(descendants(panel).filterIsInstance<JBCheckBox>()
            .any { it.text == "Enable compat deploy" })
    }

    @Test
    fun `settings reflect injection capability and connected devices`() {
        TestGlobal.init()
        val controller = Mockito.mock(JuggControlPanelController::class.java)
        val model = JuggControlPanelModel().apply {
            updateSettings(JuggControlPanelModel.Settings(
                isInjectGradleCompileEnabled = false,
                canUseBackupClasspath = false,
            ))
        }
        val panel = createPanel(model = model, controller = controller)
        javax.swing.SwingUtilities.invokeAndWait {}

        assertFalse(findSettingRow(panel, "Quick deploy").isVisible)
        assertFalse(findSettingRow(panel, "Embed changes into APK").isVisible)
        assertFalse(findSettingRow(panel, "Use project Kotlin compiler").isVisible)
        assertFalse(findSettingRow(panel, "Backup classpath").isVisible)
        assertTrue(findSettingRow(panel, "Native library hot update").isVisible)

        model.updateSettings(JuggControlPanelModel.Settings(
            isInjectGradleCompileEnabled = true,
            canUseBackupClasspath = true,
            forceCompatDevices = listOf(
                JuggControlPanelModel.Settings.ForceCompatDevice("Pixel 8 API 35", true),
            ),
        ))
        javax.swing.SwingUtilities.invokeAndWait {}

        assertTrue(findSettingRow(panel, "Quick deploy").isVisible)
        assertTrue(findSettingRow(panel, "Embed changes into APK").isVisible)
        assertTrue(findSettingRow(panel, "Use project Kotlin compiler").isVisible)
        assertTrue(findSettingRow(panel, "Backup classpath").isVisible)
        val deviceToggle = descendants(panel).filterIsInstance<JBCheckBox>()
            .first { it.text == "Force use compat deploy for Pixel 8 API 35" }
        assertTrue(deviceToggle.isSelected)

        deviceToggle.doClick()

        Mockito.verify(controller).updateForceCompatDevice("Pixel 8 API 35", false)

        findNamedComponent<JBTextField>(panel, "settings.search")!!.text = "Pixel 8"
        javax.swing.SwingUtilities.invokeAndWait {}

        assertTrue(findNamedComponent<JPanel>(panel, "settings.group.deployment")!!.isVisible)
        assertFalse(findNamedComponent<JPanel>(panel, "settings.group.runBehavior")!!.isVisible)
    }

    @Test
    fun `settings should refresh connected devices when selected again`() {
        TestGlobal.init()
        val controller = Mockito.mock(JuggControlPanelController::class.java)
        val panel = createPanel(controller = controller)
        val tabs = findComponent<JBTabbedPane>(panel)!!

        panel.selectPage("settings")
        panel.selectPage("settings")
        tabs.selectedIndex = 0
        tabs.selectedIndex = 2

        Mockito.verify(controller, Mockito.times(3)).refreshSettings()
    }

    @Test
    fun `migrated More Options actions should stay in Settings`() {
        TestGlobal.init()
        val controller = Mockito.mock(JuggControlPanelController::class.java)
        val panel = createPanel(controller = controller)

        findSettingAction(panel, "Set custom server URL").doClick()
        findSettingAction(panel, "Mark as project synced and re-init compiler").doClick()
        findSettingAction(panel, "Mark as Gradle compiled and re-init compiler").doClick()

        Mockito.verify(controller).setCustomServerUrl()
        Mockito.verify(controller).markAsProjectSyncedAndReInitCompiler()
        Mockito.verify(controller).markAsGradleCompiledAndReInitCompiler()
    }

    @Test
    fun `logs source filter should default to all and keep ide and cli mcp filters`() {
        TestGlobal.init()
        val model = JuggControlPanelModel()
        val panel = createPanel(model = model)
        model.record(JuggEvent(
            source = JuggEventSource.IDE,
            category = JuggEventCategory.COMPILE,
            phase = JuggEventPhase.COMPILING,
            status = JuggEventStatus.STARTED,
            level = JuggEventLevel.INFO,
            title = "IDE compile",
        ))
        model.record(JuggEvent(
            source = JuggEventSource.MCP,
            category = JuggEventCategory.MCP,
            phase = JuggEventPhase.PREPARING,
            status = JuggEventStatus.STARTED,
            level = JuggEventLevel.INFO,
            title = "MCP request",
        ))
        javax.swing.SwingUtilities.invokeAndWait {}

        val source = findNamedComponent<JComboBox<*>>(panel, "logs.source")!!
        val logs = findNamedComponent<JBList<JuggEvent>>(panel, "logs.events")!!
        assertEquals(listOf("ALL", "IDE", "CLI / MCP"), (0 until source.itemCount).map(source::getItemAt))
        assertEquals(listOf("IDE compile", "MCP request"), listValues(logs).map(JuggEvent::title))

        source.selectedIndex = 1
        javax.swing.SwingUtilities.invokeAndWait {}
        assertEquals(listOf("IDE compile"), listValues(logs).map(JuggEvent::title))

        source.selectedIndex = 2
        javax.swing.SwingUtilities.invokeAndWait {}
        assertEquals(listOf("MCP request"), listValues(logs).map(JuggEvent::title))
    }

    @Test
    fun `user action should appear in panel events and UserAction logs`() {
        TestGlobal.init()
        val logs = mutableListOf<String>()
        val controller = createController(CapturingLogger("root", logs))

        controller.recordUserAction("Fallback to Gradle")

        val event = controller.model.snapshot().recentEvents.single()
        assertEquals(JuggEventCategory.USER_ACTION, event.category)
        assertEquals("Action triggered", event.title)
        assertEquals("Fallback to Gradle", event.detail)
        assertEquals(listOf("[UserAction] Action triggered: Fallback to Gradle"), logs)
    }

    @Test
    fun `setting change should be recorded as a user action`() {
        TestGlobal.init()
        val logs = mutableListOf<String>()
        val controller = createController(CapturingLogger("root", logs))

        controller.updateSetting(JuggControlPanelController.Setting.QUICK_DEPLOY, true)

        val event = controller.model.snapshot().recentEvents.single()
        assertEquals(JuggEventCategory.USER_ACTION, event.category)
        assertEquals("Setting changed", event.title)
        assertEquals("Quick deploy: enabled", event.detail)
        assertEquals(listOf("[UserAction] Setting changed: Quick deploy: enabled"), logs)
    }

    @Test
    fun `native library hot update confirmation records a reinstall for the next run`() = withNativeUpdateSettings { platform ->
        JuggSettings.isEnableNativeSandboxDeploy = false
        val revision = nativeUpdateRevision()
        val logs = mutableListOf<String>()
        val controller = createController(CapturingLogger("root", logs))
        val confirmations = stubNativeUpdateConfirmation(platform) { true }

        SwingUtilities.invokeAndWait {
            controller.updateSetting(JuggControlPanelController.Setting.SO_HOT_UPDATE, true)
        }

        assertTrue(confirmations.single().contains("The next Run will reinstall the app."))
        assertTrue(JuggSettings.isEnableNativeSandboxDeploy)
        assertEquals(revision + 1, nativeUpdateRevision())
        assertEquals(listOf("[UserAction] Setting changed: Native library hot update: enabled"), logs)
        assertTrue(controller.model.snapshot().settings.nativeSandboxDeploy)
    }

    @Test
    fun `native library hot update toggle changes only after confirmation`() = withNativeUpdateSettings { platform ->
        JuggSettings.isEnableNativeSandboxDeploy = false
        val revision = nativeUpdateRevision()
        val controller = createController(CapturingLogger("root", mutableListOf()))
        controller.model.updateSettings(JuggControlPanelModel.Settings(nativeSandboxDeploy = false))
        val panel = createPanel(model = controller.model, controller = controller)
        val toggle = descendants(panel).filterIsInstance<JBCheckBox>()
            .single { it.text == "Native library hot update" }
        var confirmed = false
        stubNativeUpdateConfirmation(platform) {
            assertFalse(toggle.isSelected)
            assertFalse(JuggSettings.isEnableNativeSandboxDeploy)
            confirmed
        }

        SwingUtilities.invokeAndWait {
            toggle.doClick()
            assertFalse(toggle.isSelected)
            assertEquals(revision, nativeUpdateRevision())
            confirmed = true
            toggle.doClick()
            assertTrue(toggle.isSelected)
        }

        assertTrue(JuggSettings.isEnableNativeSandboxDeploy)
        assertTrue(controller.model.snapshot().settings.nativeSandboxDeploy)
        assertEquals(revision + 1, nativeUpdateRevision())
    }

    @Test
    fun `turning off native library hot update records a reinstall without confirmation`() = withNativeUpdateSettings { platform ->
        JuggSettings.isEnableNativeSandboxDeploy = true
        val revision = nativeUpdateRevision()
        val controller = createController(CapturingLogger("root", mutableListOf()))

        SwingUtilities.invokeAndWait {
            controller.updateSetting(JuggControlPanelController.Setting.SO_HOT_UPDATE, false)
        }

        Mockito.verify(platform, Mockito.never()).showDialog(
            Mockito.anyString(), Mockito.anyString(), Mockito.anyString(), Mockito.anyString(), Mockito.anyBoolean(),
        )
        assertFalse(JuggSettings.isEnableNativeSandboxDeploy)
        assertEquals(revision + 1, nativeUpdateRevision())
    }

    private fun withNativeUpdateSettings(run: (IPlatformApi) -> Unit) {
        TestGlobal.init()
        val previousPlatform = PlatformApi.impl
        val platform = Mockito.mock(IPlatformApi::class.java, delegatesTo<IPlatformApi>(previousPlatform))
        withIsolatedJuggTestStorage("settings.json") {
            PlatformApi.impl = platform
            try {
                run(platform)
            } finally {
                PlatformApi.impl = previousPlatform
            }
        }
    }

    private fun nativeUpdateRevision(): Long = JuggSettings.snapshot()["nativeSandboxRevision"]?.asLong ?: 0L

    private fun stubNativeUpdateConfirmation(platform: IPlatformApi, confirm: () -> Boolean): List<String> {
        val confirmations = mutableListOf<String>()
        Mockito.doAnswer { invocation ->
            confirmations.add(invocation.getArgument(1))
            confirm()
        }.`when`(platform).showDialog(
            Mockito.anyString(), Mockito.anyString(), Mockito.anyString(), Mockito.anyString(), Mockito.anyBoolean(),
        )
        return confirmations
    }

    @Test
    fun `confirm fallback when too many changes toggle updates setting and reflects in UI`() {
        TestGlobal.init()
        val logs = mutableListOf<String>()
        val controller = createController(CapturingLogger("root", logs))
        val old = JuggSettings.isConfirmFallbackWhenTooManyChanges
        try {
            assertTrue(JuggSettings.isConfirmFallbackWhenTooManyChanges)
            controller.updateSetting(JuggControlPanelController.Setting.CONFIRM_FALLBACK_WHEN_TOO_MANY_CHANGES, false)
            assertFalse(JuggSettings.isConfirmFallbackWhenTooManyChanges)
            assertFalse(controller.model.snapshot().settings.confirmFallbackWhenTooManyChanges)

            val event = controller.model.snapshot().recentEvents.single()
            assertEquals(JuggEventCategory.USER_ACTION, event.category)
            assertEquals("Setting changed", event.title)
            assertEquals("Confirm fallback when too many changes: disabled", event.detail)

            val panel = createPanel(model = controller.model, controller = controller)
            SwingUtilities.invokeAndWait {}
            val toggle = descendants(panel).filterIsInstance<JBCheckBox>()
                .first { it.text == "Confirm fallback when too many changes" }
            assertFalse(toggle.isSelected)
        } finally {
            JuggSettings.isConfirmFallbackWhenTooManyChanges = old
        }
    }

    @Test
    fun `control panel host replaces the hot reload component`() {
        val host = JuggControlPanelHost()
        val first = JPanel()
        val second = JPanel()

        host.setImpl(first)
        host.setImpl(second)

        assertEquals(1, host.componentCount)
        assertSame(second, host.getComponent(0))
    }

    @Test
    fun `control panel host refresh updates host component when manager becomes available`() {
        val host = JuggControlPanelHost()
        val realPanel = JPanel()

        val mockManager = Mockito.mock(com.sickworm.intellij.jugg.ide.IJuggManagerCaller::class.java)
        Mockito.`when`(mockManager.getJuggControlPanel("overview")).thenReturn(realPanel)

        val project = Mockito.mock(Project::class.java)
        Mockito.`when`(project.basePath).thenReturn("/mock/project")
        Mockito.`when`(project.isDisposed).thenReturn(false)

        val content = Mockito.mock(Content::class.java)
        val contentManager = Mockito.mock(ContentManager::class.java)
        val toolWindow = Mockito.mock(ToolWindow::class.java)
        val toolWindowManager = Mockito.mock(ToolWindowManager::class.java)

        Mockito.`when`(content.component).thenReturn(host)
        Mockito.`when`(contentManager.contents).thenReturn(arrayOf(content))
        Mockito.`when`(toolWindow.contentManager).thenReturn(contentManager)
        Mockito.`when`(toolWindowManager.getToolWindow(JuggControlPanelHost.TOOL_WINDOW_ID)).thenReturn(toolWindow)
        Mockito.doReturn(toolWindowManager).`when`(project).getService(ToolWindowManager::class.java)

        val loader = Mockito.mock(com.sickworm.intellij.jugg.loader.JuggLoader::class.java)
        Mockito.`when`(loader.juggManager).thenReturn(mockManager)

        val instanceSetField = com.sickworm.intellij.jugg.loader.JuggInitializer::class.java.getDeclaredField("instanceSet")
        instanceSetField.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        val instanceSet = instanceSetField.get(com.sickworm.intellij.jugg.loader.JuggInitializer) as MutableMap<String, com.sickworm.intellij.jugg.loader.JuggLoader>
        instanceSet["/mock/project"] = loader

        val controller = JuggControlPanelController(
            project = project,
            manager = Mockito.mock(JuggManager::class.java),
            deployTargetManager = Mockito.mock(IDeployTargetManager::class.java),
            deployHistoryManager = Mockito.mock(IDeployHistoryManager::class.java),
            deployFileManager = Mockito.mock(DeployFileManager::class.java),
            logger = Logger.getInstance("test"),
        )

        try {
            controller.onManagerReady()
            javax.swing.SwingUtilities.invokeAndWait {}

            assertEquals(1, host.componentCount)
            assertSame(realPanel, host.getComponent(0))
        } finally {
            instanceSet.remove("/mock/project")
        }
    }

    @Test
    fun `control panel renders the latest model snapshot`() {
        TestGlobal.init()
        val model = JuggControlPanelModel()
        val panel = createPanel(model = model)

        model.updateContext(JuggPanelContext(
            configuration = "run demo",
            packageName = "com.sickworm.demo",
            devices = listOf("Pixel 8 API 35"),
            changedFileCount = 3,
            hasBaseline = true,
        ))
        model.record(JuggEvent(
            taskId = "task-1",
            source = JuggEventSource.IDE,
            category = JuggEventCategory.COMPILE,
            phase = JuggEventPhase.COMPILING,
            status = JuggEventStatus.STARTED,
            level = JuggEventLevel.INFO,
            title = "Compiling 3 changed files",
            timestamp = 1L,
        ))
        javax.swing.SwingUtilities.invokeAndWait {}

        assertEquals(null, findNamedComponent<JLabel>(panel, "overview.configuration"))
        assertEquals(null, findNamedComponent<JLabel>(panel, "overview.package"))
        assertEquals(null, findNamedComponent<JLabel>(panel, "overview.devices"))
        assertEquals("Compiling", findNamedComponent<JLabel>(panel, "overview.currentTask")?.text)
    }

    @Test
    fun `recent runs should show successful deploy result and total duration`() {
        TestGlobal.init()
        val model = JuggControlPanelModel()
        val panel = createPanel(model = model)
        val event = JuggEvent(
            taskId = "task-1",
            source = JuggEventSource.IDE,
            category = JuggEventCategory.COMPILE,
            phase = JuggEventPhase.COMPILING,
            status = JuggEventStatus.STARTED,
            level = JuggEventLevel.INFO,
            title = "Compiling",
            timestamp = 1_000L,
            compileMode = JuggEvent.CompileMode.INCREMENTAL,
        )
        model.record(event)
        model.record(event.copy(
            status = JuggEventStatus.SUCCEEDED, title = "Compiled",
            timestamp = 2_000L,
            durationMillis = 2_400L,
        ))
        model.record(event.copy(
            category = JuggEventCategory.DEPLOY,
            phase = JuggEventPhase.DEPLOYING,
            status = JuggEventStatus.SUCCEEDED,
            title = "Deployed",
            timestamp = 3_000L,
            durationMillis = 250L,
        ))
        model.record(event.copy(
            category = JuggEventCategory.DEPLOY,
            phase = JuggEventPhase.COMPLETED,
            status = JuggEventStatus.SUCCEEDED,
            title = "Completed",
            timestamp = 4_000L,
            durationMillis = 3_000L,
            deployType = JuggDeployData.DeployType.HOT_RELOAD,
            isTaskTerminal = true,
        ))
        javax.swing.SwingUtilities.invokeAndWait {}

        val text = renderRecentRunText(panel)

        assertTrue(text.contains("Incremental → Hot reload"))
        assertTrue(text.contains("3.0s"))
        assertTrue(!text.contains("0.3s"))
        assertTrue(!text.contains("2.4s"))
        assertTrue(!text.contains("ms"))
    }

    @Test
    fun `recent runs should always show terminal result and total duration`() {
        TestGlobal.init()

        assertRecentRunText(
            terminalCategory = JuggEventCategory.COMPILE,
            terminalStatus = JuggEventStatus.SUCCEEDED,
            expectedResult = "Compile only",
        )
        assertRecentRunText(
            terminalCategory = JuggEventCategory.COMPILE,
            terminalStatus = JuggEventStatus.FAILED,
            expectedResult = "Compile failed",
        )
        assertRecentRunText(
            terminalCategory = JuggEventCategory.DEPLOY,
            terminalStatus = JuggEventStatus.FAILED,
            expectedResult = "Deploy failed",
        )
        assertRecentRunText(
            terminalCategory = JuggEventCategory.DEPLOY,
            terminalStatus = JuggEventStatus.FAILED,
            detail = "No device found. Stop deploying.",
            expectedResult = "No device",
        )
    }

    @Test
    fun `mock model uses the same rendering path and can switch back to real data`() {
        TestGlobal.init()
        val realModel = JuggControlPanelModel().apply {
            updateContext(JuggPanelContext(configuration = "real configuration"))
        }
        val panel = createPanel(model = realModel)
        val mockModel = MockJuggControlPanelModel().apply {
            load(MockJuggControlPanelModel.Scenario.RUNNING)
        }

        panel.bindModel(mockModel.model)
        javax.swing.SwingUtilities.invokeAndWait {}
        assertEquals("Compiling", findNamedComponent<JLabel>(panel, "overview.currentTask")?.text)

        panel.bindModel(realModel)
        javax.swing.SwingUtilities.invokeAndWait {}
        assertEquals("Full Gradle build required", findNamedComponent<JLabel>(panel, "overview.currentTask")?.text)
    }

    @Test
    fun `single column rows should stay left aligned`() {
        val component = JuggRunSettingsComponent()
        val androidTestCheckBox = readPrivateField<JCheckBox>(component, "enableAndroidTestCheckBox")
        val rowPanel = invokeCreatePairPanel(component, androidTestCheckBox, null)

        assertEquals(Component.LEFT_ALIGNMENT, rowPanel.alignmentX, 0.0f)
    }

    @Test
    fun `settings editor layers should advertise left alignment`() {
        val component = JuggRunSettingsComponent()
        val wrapper = JuggRunSettingsComponentWrapper()
        wrapper.setImpl(component)

        assertEquals(Component.LEFT_ALIGNMENT, wrapper.alignmentX, 0.0f)
        assertEquals(Component.LEFT_ALIGNMENT, component.alignmentX, 0.0f)
    }

    @Test
    fun `settings component should fill wide editor instead of drifting to center`() {
        val component = JuggRunSettingsComponent()
        component.updateUi(JuggRunConfigurationOptions().apply {
            isRemoteCompile = true
            syncMode = SyncMode.RSYNC_SIMPLE.modeName
        }, "jugg:test")
        val wrapper = JuggRunSettingsComponentWrapper()
        wrapper.setImpl(component)

        layoutInWideParent(wrapper, width = 1600, height = 900)

        assertEquals(0, component.x)
        assertEquals(wrapper.width, component.width)
    }

    @Test
    fun `remote exclude patterns should round trip between settings and component`() {
        val component = JuggRunSettingsComponent()
        component.updateUi(JuggRunConfigurationOptions().apply {
            isRemoteCompile = true
            syncMode = SyncMode.RSYNC_SIMPLE.modeName
            remoteSyncExcludePatterns = "app/src/debug/mock/**\n**/*.keystore"
        }, "jugg:test")

        val textField = readPrivateField<JBTextField>(component, "remoteSyncExcludePatternsTextField")
        assertEquals(
            "local.properties; .idea/; *.iml; .git/objects/; .git/modules/; .cxx/",
            textField.text,
        )

        textField.text = "local-temp/; **/*.dat"
        val options = JuggRunConfigurationOptions()
        component.updateJuggRunConfigurationOptions(options)

        assertEquals("local-temp/; **/*.dat", options.remoteSyncExcludePatterns)
        assertTrue(options.isRemoteSyncExcludePatternsCustomized)
    }

    @Test
    fun `customized remote exclude patterns should display configured list and allow clearing`() {
        val component = JuggRunSettingsComponent()
        component.updateUi(JuggRunConfigurationOptions().apply {
            isRemoteCompile = true
            syncMode = SyncMode.RSYNC_SIMPLE.modeName
            remoteSyncExcludePatterns = "local-temp/**"
            isRemoteSyncExcludePatternsCustomized = true
        }, "jugg:test")

        val textField = readPrivateField<JBTextField>(component, "remoteSyncExcludePatternsTextField")
        assertEquals("local-temp/**", textField.text)

        textField.text = ""
        val options = JuggRunConfigurationOptions()
        component.updateJuggRunConfigurationOptions(options)

        assertNull(options.remoteSyncExcludePatterns)
        assertTrue(options.isRemoteSyncExcludePatternsCustomized)
    }

    @Test
    fun `default remote exclude patterns should save as not customized`() {
        val component = JuggRunSettingsComponent()
        component.updateUi(JuggRunConfigurationOptions().apply {
            isRemoteCompile = true
            syncMode = SyncMode.RSYNC_SIMPLE.modeName
            remoteSyncExcludePatterns = "local-temp/**"
            isRemoteSyncExcludePatternsCustomized = true
        }, "jugg:test")

        val textField = readPrivateField<JBTextField>(component, "remoteSyncExcludePatternsTextField")
        textField.text =
            "local.properties; .idea/; *.iml; .git/objects/; .git/modules/; .cxx/"
        val options = JuggRunConfigurationOptions()
        component.updateJuggRunConfigurationOptions(options)

        assertNull(options.remoteSyncExcludePatterns)
        assertFalse(options.isRemoteSyncExcludePatternsCustomized)
    }

    @Test
    fun `remote exclude patterns should use semicolon in tooltip without owning placeholder hint`() {
        val component = JuggRunSettingsComponent()
        val textField = readPrivateField<JBTextField>(component, "remoteSyncExcludePatternsTextField")

        assertTrue(textField.emptyText.text.isNotBlank())
        assertTrue(textField.emptyText.text.contains(";"))
        assertTrue(textField.toolTipText.contains(";"))
    }

    @Test
    fun `remote exclude patterns should explain rsync matching difference from gitignore`() {
        val component = JuggRunSettingsComponent()
        val label = readPrivateField<JLabel>(component, "remoteSyncExcludePatternsLabel")
        val textField = readPrivateField<JBTextField>(component, "remoteSyncExcludePatternsTextField")

        assertEquals("Exclude patterns:", label.text)
        assertTrue(textField.toolTipText.contains("not gitignore"))
        assertTrue(textField.toolTipText.contains("Default patterns"))
        assertTrue(textField.toolTipText.contains("clear"))
        assertTrue(textField.toolTipText.contains("applied as entered"))
        assertTrue(textField.toolTipText.contains("Leading /"))
        assertTrue(textField.toolTipText.contains(".gradle and build are always excluded"))
    }

    @Test
    fun `remote single line fields should not stretch to exclude patterns height`() {
        val component = JuggRunSettingsComponent()
        component.updateUi(JuggRunConfigurationOptions().apply {
            isRemoteCompile = true
            syncMode = SyncMode.IFT.modeName
        }, "jugg:test")

        layoutInWideParent(component, width = 1200, height = component.preferredSize.height)

        val userTextField = readPrivateField<JTextField>(component, "userTextField")
        assertEquals(userTextField.preferredSize.height, userTextField.height)
    }

    @Test
    fun `remote exclude patterns should use single line field height`() {
        val component = JuggRunSettingsComponent()
        component.updateUi(JuggRunConfigurationOptions().apply {
            isRemoteCompile = true
            syncMode = SyncMode.IFT.modeName
        }, "jugg:test")

        layoutInWideParent(component, width = 1200, height = component.preferredSize.height)

        val userTextField = readPrivateField<JTextField>(component, "userTextField")
        val excludePatternsTextField = readPrivateField<JBTextField>(component, "remoteSyncExcludePatternsTextField")
        assertEquals(userTextField.height, excludePatternsTextField.height)
    }

    private fun <T> readPrivateField(target: Any, fieldName: String): T {
        val field = target.javaClass.getDeclaredField(fieldName)
        field.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        return field.get(target) as T
    }

    private fun createController(
        logger: Logger,
        manager: JuggManager = Mockito.mock(JuggManager::class.java),
    ): JuggControlPanelController {
        return JuggControlPanelController(
            project = mockProject(),
            manager = manager,
            deployTargetManager = Mockito.mock(IDeployTargetManager::class.java),
            deployHistoryManager = Mockito.mock(IDeployHistoryManager::class.java),
            deployFileManager = Mockito.mock(DeployFileManager::class.java),
            logger = logger,
        )
    }

    private fun mockProject(): Project {
        val project = Mockito.mock(Project::class.java)
        Mockito.doReturn(Mockito.mock(RunManager::class.java)).`when`(project).getService(RunManager::class.java)
        return project
    }

    private fun createPanel(
        project: Project = mockProject(),
        model: JuggControlPanelModel = JuggControlPanelModel(),
        controller: JuggControlPanelController = Mockito.mock(JuggControlPanelController::class.java),
    ): JuggControlPanel {
        return JuggControlPanel(project, model, controller)
    }

    private fun <T> listValues(list: JBList<T>): List<T> {
        return (0 until list.model.size).map(list.model::getElementAt)
    }

    private fun assertRecentRunText(
        terminalCategory: JuggEventCategory,
        terminalStatus: JuggEventStatus,
        detail: String? = null,
        expectedResult: String,
    ) {
        val model = JuggControlPanelModel()
        val panel = createPanel(model = model)
        val started = JuggEvent(
            taskId = "task",
            source = JuggEventSource.IDE,
            category = JuggEventCategory.COMPILE,
            phase = JuggEventPhase.COMPILING,
            status = JuggEventStatus.STARTED,
            level = JuggEventLevel.INFO,
            title = "Compiling",
            timestamp = 1_000L,
            compileMode = JuggEvent.CompileMode.INCREMENTAL,
        )
        model.record(started)
        model.record(started.copy(
            category = terminalCategory,
            phase = JuggEventPhase.COMPLETED,
            status = terminalStatus,
            level = if (terminalStatus == JuggEventStatus.FAILED) JuggEventLevel.WARN else JuggEventLevel.INFO,
            title = expectedResult,
            detail = detail,
            timestamp = 2_500L,
            durationMillis = 1_500L,
            isTaskTerminal = true,
        ))
        javax.swing.SwingUtilities.invokeAndWait {}

        val text = renderRecentRunText(panel)
        assertTrue(text.contains("Incremental → $expectedResult"))
        assertTrue(text.contains("1.5s"))
    }

    private fun renderRecentRunText(panel: JuggControlPanel): String {
        val list = findNamedComponent<JBList<JuggControlPanelModel.RunSummary>>(panel, "overview.recentRunsList")!!
        val value = list.model.getElementAt(0)
        val renderer = list.cellRenderer.getListCellRendererComponent(list, value, 0, false, false)
                as SimpleColoredComponent
        return renderer.getCharSequence(false).toString()
    }

    private inline fun <reified T : Component> findNamedComponent(component: Component, name: String): T? {
        return descendants(component).filterIsInstance<T>().firstOrNull { it.name == name }
    }

    private inline fun <reified T : Component> findComponent(component: Component): T? {
        return descendants(component).filterIsInstance<T>().firstOrNull()
    }

    private fun findSettingRow(panel: JuggControlPanel, label: String): JComponent {
        return descendants(panel).filterIsInstance<JComponent>()
            .first { it.name?.startsWith("$label ") == true }
    }

    private fun findSettingAction(panel: JuggControlPanel, label: String): ActionLink {
        val row = findSettingRow(panel, label)
        return descendants(row).filterIsInstance<ActionLink>().single()
    }

    private fun descendants(component: Component): Sequence<Component> = sequence {
        yield(component)
        if (component is Container) {
            component.components.forEach { yieldAll(descendants(it)) }
        }
    }

    private fun invokeCreatePairPanel(component: JuggRunSettingsComponent, left: JCheckBox, right: Any?): javax.swing.JPanel {
        val method = component.javaClass.getDeclaredMethod(
            "createPairPanel",
            javax.swing.JComponent::class.java,
            javax.swing.JComponent::class.java,
            Int::class.javaPrimitiveType,
            Boolean::class.javaPrimitiveType,
            Boolean::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
        )
        method.isAccessible = true
        return method.invoke(component, left, right, 0, false, true, 4, 0) as javax.swing.JPanel
    }

    private fun layoutInWideParent(component: Component, width: Int, height: Int) {
        val parent = JPanel()
        parent.layout = BoxLayout(parent, BoxLayout.Y_AXIS)
        parent.add(component)
        parent.setSize(width, height)
        layoutRecursively(parent)
    }

    private fun layoutRecursively(component: Component) {
        if (component is Container) {
            component.doLayout()
            component.components.forEach { layoutRecursively(it) }
        }
    }
}

private class CapturingLogger(
    private val category: String,
    private val infos: MutableList<String>,
) : DefaultLogger(category), ITestStdoutLogger {
    override fun deriveTag(tag: String): Logger = CapturingLogger(tag, infos)

    override fun info(message: String?) {
        infos.add("[$category] $message")
    }
}
