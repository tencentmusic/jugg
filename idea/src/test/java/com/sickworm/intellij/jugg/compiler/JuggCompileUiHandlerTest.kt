package com.sickworm.intellij.jugg.compiler

import com.android.tools.idea.run.IdeService
import com.intellij.openapi.application.Application
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.Logger
import com.intellij.execution.process.ProcessOutputType
import com.intellij.openapi.project.Project
import com.intellij.openapi.wm.ToolWindow
import com.intellij.openapi.wm.ToolWindowManager
import javax.swing.SwingUtilities
import com.sickworm.intellij.jugg.deploy.instrument.InstrumentationEvent
import com.sickworm.intellij.jugg.deploy.run.JuggInstallSession.PromptAction
import com.sickworm.intellij.jugg.compiler.ui.TooManyChangesConfirmResult
import com.sickworm.intellij.jugg.ide.bean.ConfirmResult
import com.sickworm.intellij.jugg.ide.bean.IProcessHandler
import com.sickworm.intellij.jugg.ide.bean.JuggGradleCompileOptions
import com.sickworm.intellij.jugg.ide.ui.CommonConfirmDialog
import com.sickworm.intellij.jugg.project.dependency.DependencyDiffResultSet
import org.junit.Assert
import org.junit.Test
import org.mockito.Mockito

class JuggCompileUiHandlerTest {

    @Test
    fun `manual downgrade confirmation preserves data or uninstalls only as selected`() {
        val application = Mockito.mock(Application::class.java)
        Mockito.doAnswer { invocation ->
            invocation.getArgument<Runnable>(0).run()
            null
        }.`when`(application).invokeAndWait(Mockito.any(Runnable::class.java))
        val choices = mapOf(
            ConfirmResult.POSITIVE to PromptAction.ALLOW_DOWNGRADE,
            ConfirmResult.LEFT to PromptAction.UNINSTALL,
            ConfirmResult.NEGATIVE to PromptAction.CANCEL,
            ConfirmResult.CANCEL to PromptAction.CANCEL,
        )

        Mockito.mockStatic(ApplicationManager::class.java).use { applicationManager ->
            applicationManager.`when`<Application> { ApplicationManager.getApplication() }.thenReturn(application)
            val handler = createHandler()
            for ((choice, expected) in choices) {
                Mockito.mockConstruction(CommonConfirmDialog::class.java) { dialog, _ ->
                    Mockito.`when`(dialog.showAndGet()).thenReturn(choice == ConfirmResult.POSITIVE)
                    Mockito.`when`(dialog.isClickCloseButton).thenReturn(choice == ConfirmResult.CANCEL)
                    Mockito.`when`(dialog.isClickLeftButton).thenReturn(choice == ConfirmResult.LEFT)
                }.use {
                    Assert.assertEquals(expected, handler.confirmDeployPrompt("INSTALL_FAILED_VERSION_DOWNGRADE"))
                }
            }
        }
    }

    @Test
    fun `rpc installation errors automatically authorize uninstall without a dialog`() {
        val handler = createHandler(isRpcMode = true)

        for (message in listOf("INSTALL_FAILED_VERSION_DOWNGRADE", "INSTALL_FAILED_UPDATE_INCOMPATIBLE")) {
            Assert.assertEquals(PromptAction.UNINSTALL, handler.confirmDeployPrompt(message))
        }
    }

    @Test
    fun `other installation errors preserve the existing uninstall confirmation`() {
        val handler = createHandler()
        val message = "INSTALL_FAILED_UPDATE_INCOMPATIBLE"

        for (confirmed in listOf(false, true)) {
            Mockito.mockConstruction(IdeService::class.java) { service, _ ->
                Mockito.`when`(service.prompt(message)).thenReturn(confirmed)
            }.use {
                val expected = if (confirmed) PromptAction.UNINSTALL else PromptAction.CANCEL
                Assert.assertEquals(expected, handler.confirmDeployPrompt(message))
            }
        }
    }

    private fun createHandler(
        isRpcMode: Boolean = false,
        isGradleCacheRefreshRequested: Boolean = false,
        testEventSinkFactory: ((String, Boolean) -> ((InstrumentationEvent) -> Unit)?)? = null,
    ): JuggCompileUiHandler {
        val project = Mockito.mock(Project::class.java)
        val options = Mockito.mock(JuggGradleCompileOptions::class.java)
        return JuggCompileUiHandler(
            project = project,
            isForceGradleCompile = false,
            isRpcMode = isRpcMode,
            juggGradleCompileOptions = options,
            logger = Logger.getInstance("JuggCompileUiHandlerTest"),
            isGradleCacheRefreshRequested = isGradleCacheRefreshRequested,
            testEventSinkFactory = testEventSinkFactory,
        )
    }

    @Test
    fun `confirmFallbackWhenNoFileChanges returns NEGATIVE in androidTest scenario`() {
        val handler = createHandler(
            testEventSinkFactory = { _, _ -> null }
        )
        val result = handler.confirmFallbackWhenNoFileChanges()
        Assert.assertEquals(ConfirmResult.NEGATIVE, result)
    }

    @Test
    fun `confirmFallbackWhenNoFileChanges returns NEGATIVE in rpc mode`() {
        val handler = createHandler(isRpcMode = true)
        val result = handler.confirmFallbackWhenNoFileChanges()
        Assert.assertEquals(ConfirmResult.NEGATIVE, result)
    }

    @Test
    fun `confirmTooManyChanges returns FALLBACK in rpc mode`() {
        val handler = createHandler(isRpcMode = true)
        val result = handler.confirmTooManyChanges(TooManyChangesInfo(0, 1, 1))
        Assert.assertEquals(TooManyChangesConfirmResult.FALLBACK, result)
    }


    @Test
    fun `IDE preference disables the too many changes dialog`() {
        val old = com.sickworm.intellij.jugg.ide.bean.JuggSettings.isConfirmFallbackWhenTooManyChanges
        try {
            com.sickworm.intellij.jugg.ide.bean.JuggSettings.isConfirmFallbackWhenTooManyChanges = false
            Assert.assertEquals(TooManyChangesConfirmResult.FALLBACK,
                createHandler().confirmTooManyChanges(TooManyChangesInfo(0, 1, 1)))
        } finally {
            com.sickworm.intellij.jugg.ide.bean.JuggSettings.isConfirmFallbackWhenTooManyChanges = old
        }
    }

    @Test
    fun `default handler is not rpc mode`() {
        Assert.assertFalse(CompileUiHandler.DEFAULT.isRpcMode)
    }

    @Test
    fun `jugg handler exposes rpc mode`() {
        Assert.assertTrue(createHandler(isRpcMode = true).isRpcMode)
        Assert.assertFalse(createHandler(isRpcMode = false).isRpcMode)
    }

    @Test
    fun `force gradle handler keeps cache refresh request`() {
        Assert.assertTrue(createHandler(isGradleCacheRefreshRequested = true).isGradleCacheRefreshRequested)
    }

    @Test
    fun `confirmDependencyChanges returns POSITIVE in rpc mode`() {
        val result = createHandler(isRpcMode = true).confirmDependencyChanges(DependencyDiffResultSet.createEmpty())

        Assert.assertEquals(ConfirmResult.POSITIVE, result)
    }

    @Test
    fun `onDeployUiMessage should write stdout in IDE mode`() {
        val handler = createHandler(isRpcMode = false)
        val captured = mutableListOf<String>()
        handler.processHandler = object : IProcessHandler {
            override var isCanceledByNextTask: Boolean = false
            override val isCanceled: Boolean = false
            override var cancelAction: (() -> Unit)? = null
            override fun notifyTextAvailable(text: String, outputType: com.intellij.openapi.util.Key<*>) {
                if (outputType == ProcessOutputType.STDOUT) captured.add(text)
            }
            override fun detachProcess() = Unit
            override fun destroyProcess() = Unit
        }

        handler.onDeployUiMessage("Android Test Results Matrix")

        Assert.assertTrue(captured.any { it.contains("Android Test Results Matrix") })
    }

    @Test
    fun `showRunWindow activates Run tool window in rpc mode`() {
        val project = Mockito.mock(Project::class.java)
        val toolWindowManager = Mockito.mock(ToolWindowManager::class.java)
        val runToolWindow = Mockito.mock(ToolWindow::class.java)
        Mockito.`when`(project.getService(ToolWindowManager::class.java)).thenReturn(toolWindowManager)
        Mockito.`when`(toolWindowManager.getToolWindow("Run")).thenReturn(runToolWindow)
        val handler = JuggCompileUiHandler(
            project = project,
            isForceGradleCompile = false,
            isRpcMode = true,
            juggGradleCompileOptions = Mockito.mock(JuggGradleCompileOptions::class.java),
            logger = Logger.getInstance("JuggCompileUiHandlerTest"),
        )

        handler.showRunWindow()
        SwingUtilities.invokeAndWait {}

        Mockito.verify(runToolWindow).activate(null)
    }

    @Test
    fun `confirmBackupOnCompileCommandChange renders branch, command, and combined switch prompts`() {
        val application = Mockito.mock(Application::class.java)
        Mockito.doAnswer { invocation ->
            invocation.getArgument<Runnable>(0).run()
            null
        }.`when`(application).invokeAndWait(Mockito.any(Runnable::class.java))

        val baseInfo = CacheSwitchBackupPromptInfo(
            currentCompileCommand = "./gradlew :app:assembleDebug",
            nextCompileCommand = "./gradlew :app:assembleDebug",
            currentProjectSnapshotCount = 1,
            maxSnapshotsPerProject = 3,
            currentGlobalSizeBytes = 1024L,
            maxTotalSizeBytes = 10L * 1024 * 1024 * 1024,
            willEvictByCount = false,
            willEvictBySize = false,
            evictedSnapshotLabels = emptyList(),
            quotaBlocked = false,
        )

        val cases = listOf(
            baseInfo.copy(
                currentBranch = "main",
                nextBranch = "feature/pay",
                isBranchChanged = true,
                isCompileCommandChanged = false,
                hasIncomingRecoveryCandidate = false,
                willEvictByCount = true,
                currentProjectSnapshotCount = 5,
                maxSnapshotsPerProject = 5,
                evictedSnapshotLabels = listOf("old-branch"),
            ) to listOf(
                "You switched branch",
                "main",
                "feature/pay",
                "Back up cache for",
                "Next time you switch back, Jugg can restore it and skip Gradle.",
                "Cache snapshot limit reached (5/5)",
                "(<code>old-branch</code>)",
                "<font color='#",
            ),
            baseInfo.copy(
                currentBranch = "feature/pay",
                nextBranch = "main",
                isBranchChanged = true,
                isCompileCommandChanged = false,
                hasIncomingRecoveryCandidate = true,
            ) to listOf(
                "You switched branch",
                "feature/pay",
                "main",
                "Back up cache for",
                "<font color='#",
            ),
            baseInfo.copy(
                currentBranch = "main",
                nextBranch = null,
                isBranchChanged = true,
                isCompileCommandChanged = false,
                hasIncomingRecoveryCandidate = false,
            ) to listOf("You switched branch", "main", "detached HEAD"),
            baseInfo.copy(
                nextCompileCommand = "./gradlew :app:assembleRelease",
                isBranchChanged = false,
                isCompileCommandChanged = true,
                hasIncomingRecoveryCandidate = false,
            ) to listOf(
                "Compile command changed.",
                "<table",
                ">Previous</font>",
                ">New</font>",
                ">./gradlew</font>",
                "<b><font color='#",
                ":app:assembleDebug</font></b>",
                ":app:assembleRelease</font></b>",
                "Back up cache for",
                "<code>:app:assembleDebug</code>",
            ),
            baseInfo.copy(
                nextCompileCommand = "./gradlew :app:assembleRelease",
                isBranchChanged = false,
                isCompileCommandChanged = true,
                hasIncomingRecoveryCandidate = true,
            ) to listOf(
                "Compile command changed.",
                "Back up cache for",
                "<code>:app:assembleDebug</code>",
            ),
            baseInfo.copy(
                currentCompileCommand = "./gradlew :app:assembleDebug -Penv=dev --offline",
                nextCompileCommand = "./gradlew :app:assembleDebug -Penv=qa -Pabi=arm64",
                isBranchChanged = false,
                isCompileCommandChanged = true,
                hasIncomingRecoveryCandidate = true,
            ) to listOf(
                "Compile command changed.",
                ">./gradlew</font>",
                ">:app:assembleDebug</font>",
                "-Penv=dev</font></b>",
                "--offline</font></b>",
                "-Penv=qa</font></b>",
                "-Pabi=arm64</font></b>",
                "Back up the previous cache?",
            ),
            baseInfo.copy(
                currentCompileCommand = "./gradlew :app:assembleDebug",
                nextCompileCommand = "./gradlew.bat :app:assembleDebug",
                isBranchChanged = false,
                isCompileCommandChanged = true,
                hasIncomingRecoveryCandidate = false,
            ) to listOf(
                "Compile command changed.",
                "Back up the previous cache?",
            ),
            baseInfo.copy(
                nextCompileCommand = "./gradlew :app:assembleRelease",
                currentBranch = "main",
                nextBranch = "release/4.0",
                isBranchChanged = true,
                isCompileCommandChanged = true,
                hasIncomingRecoveryCandidate = false,
            ) to listOf(
                "and compile command changed.",
                "main",
                "release/4.0",
                "<table",
                ">Previous</font>",
                ">New</font>",
                ":app:assembleRelease</font></b>",
                "Back up cache for",
            ),
        )

        val oldPolicy = com.sickworm.intellij.jugg.ide.bean.JuggSettings.cacheBackupOnCompileCommandChange
        try {
            Mockito.mockStatic(ApplicationManager::class.java).use { applicationManager ->
                applicationManager.`when`<Application> { ApplicationManager.getApplication() }.thenReturn(application)
                val handler = createHandler()
                for ((info, expectedSubstrings) in cases) {
                    var capturedTitle = ""
                    var capturedContent = ""
                    var capturedOkButton = ""
                    var capturedNegativeButton = ""
                    var capturedLeftButton = ""
                    Mockito.mockConstruction(CommonConfirmDialog::class.java) { dialog, ctx ->
                        capturedTitle = ctx.arguments()[0] as String
                        capturedContent = ctx.arguments()[1] as String
                        capturedOkButton = ctx.arguments()[2] as String
                        capturedNegativeButton = ctx.arguments()[3] as String
                        capturedLeftButton = ctx.arguments()[5] as String
                        Mockito.`when`(dialog.checkBox).thenReturn(com.intellij.ui.components.JBCheckBox())
                        Mockito.`when`(dialog.showAndGet()).thenReturn(true)
                    }.use {
                        Assert.assertEquals(
                            CacheSwitchBackupConfirmResult.BACKUP,
                            handler.confirmBackupOnCompileCommandChange(info),
                        )
                    }
                    Assert.assertEquals("Back up Jugg cache before switching", capturedTitle)
                    Assert.assertEquals("Back up", capturedOkButton)
                    Assert.assertEquals("Don't back up", capturedNegativeButton)
                    Assert.assertEquals("Cancel", capturedLeftButton)
                    for (sub in expectedSubstrings) {
                        Assert.assertTrue("Expected '$sub' in dialog HTML: $capturedContent", capturedContent.contains(sub))
                    }
                    Assert.assertFalse("Should omit fallback action noise: $capturedContent", capturedContent.contains("fall back to Gradle"))
                    Assert.assertFalse("Should omit restore action noise: $capturedContent", capturedContent.contains("restore its saved cache"))
                    Assert.assertFalse("Should omit restore action noise: $capturedContent", capturedContent.contains("restore saved cache"))
                }

                // Remember choice persists "never" on negative decline and "auto" on positive confirm.
                val branchOnlyInfo = baseInfo.copy(
                    currentBranch = "main",
                    nextBranch = "feature/pay",
                    isBranchChanged = true,
                    isCompileCommandChanged = false,
                )
                Mockito.mockConstruction(CommonConfirmDialog::class.java) { dialog, _ ->
                    val checked = com.intellij.ui.components.JBCheckBox().apply { isSelected = true }
                    Mockito.`when`(dialog.checkBox).thenReturn(checked)
                    Mockito.`when`(dialog.showAndGet()).thenReturn(false)
                    Mockito.`when`(dialog.isClickCloseButton).thenReturn(false)
                    Mockito.`when`(dialog.isClickLeftButton).thenReturn(false)
                }.use {
                    Assert.assertEquals(
                        CacheSwitchBackupConfirmResult.SKIP,
                        handler.confirmBackupOnCompileCommandChange(branchOnlyInfo),
                    )
                }
                Assert.assertEquals(
                    com.sickworm.intellij.jugg.ide.bean.JuggSettings.CACHE_BACKUP_NEVER,
                    com.sickworm.intellij.jugg.ide.bean.JuggSettings.cacheBackupOnCompileCommandChange,
                )

                Mockito.mockConstruction(CommonConfirmDialog::class.java) { dialog, _ ->
                    val checked = com.intellij.ui.components.JBCheckBox().apply { isSelected = true }
                    Mockito.`when`(dialog.checkBox).thenReturn(checked)
                    Mockito.`when`(dialog.showAndGet()).thenReturn(true)
                }.use {
                    Assert.assertEquals(
                        CacheSwitchBackupConfirmResult.BACKUP,
                        handler.confirmBackupOnCompileCommandChange(branchOnlyInfo),
                    )
                }
                Assert.assertEquals(
                    com.sickworm.intellij.jugg.ide.bean.JuggSettings.CACHE_BACKUP_AUTO,
                    com.sickworm.intellij.jugg.ide.bean.JuggSettings.cacheBackupOnCompileCommandChange,
                )
            }
        } finally {
            if (oldPolicy == com.sickworm.intellij.jugg.ide.bean.JuggSettings.CACHE_BACKUP_ASK) {
                com.sickworm.intellij.jugg.ide.bean.JuggSettingsEditor().reset("cacheBackupOnCompileCommandChange")
            } else {
                com.sickworm.intellij.jugg.ide.bean.JuggSettingsEditor().set("cacheBackupOnCompileCommandChange", oldPolicy)
            }
        }
    }

    @Test
    fun `confirmBackupOnCompileCommandChange supports manage link on eviction, multi-eviction copy, and quotaBlocked action`() {
        val application = Mockito.mock(Application::class.java)
        Mockito.doAnswer { invocation ->
            invocation.getArgument<Runnable>(0).run()
            null
        }.`when`(application).invokeAndWait(Mockito.any(Runnable::class.java))

        val controller = Mockito.mock(com.sickworm.intellij.jugg.ide.ui.JuggControlPanelController::class.java)
        val project = Mockito.mock(Project::class.java)
        val handler = JuggCompileUiHandler(
            project = project,
            isForceGradleCompile = false,
            isRpcMode = false,
            juggGradleCompileOptions = Mockito.mock(JuggGradleCompileOptions::class.java),
            logger = Logger.getInstance("JuggCompileUiHandlerTest"),
            userActions = controller,
        )

        val multiEvictInfo = CacheSwitchBackupPromptInfo(
            currentCompileCommand = "./gradlew :app:assembleDebug",
            nextCompileCommand = "./gradlew :app:assembleDebug",
            currentProjectSnapshotCount = 5,
            maxSnapshotsPerProject = 3,
            currentGlobalSizeBytes = 1024L,
            maxTotalSizeBytes = 10L * 1024 * 1024 * 1024,
            willEvictByCount = true,
            willEvictBySize = false,
            evictedSnapshotLabels = listOf(
                "old-1",
                "old-2",
                "old-3",
                "old-4",
            ),
            quotaBlocked = false,
            currentBranch = "main",
            nextBranch = "feature/new",
            isBranchChanged = true,
            isCompileCommandChanged = false,
        )

        val oldPolicy = com.sickworm.intellij.jugg.ide.bean.JuggSettings.cacheBackupOnCompileCommandChange
        try {
            Mockito.mockStatic(ApplicationManager::class.java).use { applicationManager ->
                applicationManager.`when`<Application> { ApplicationManager.getApplication() }.thenReturn(application)

                // 1. Multi-eviction warning renders plural + overflow count and exposes Manage snapshots link;
                //    clicking the link opens snapshot manager with allowSaveCurrent=false and returns RETRY_AFTER_MANAGE without persisting rememberChoice.
                var capturedContent = ""
                var capturedLinkNames = emptyList<String>()
                Mockito.mockConstruction(CommonConfirmDialog::class.java) { dialog, ctx ->
                    capturedContent = ctx.arguments()[1] as String
                    @Suppress("UNCHECKED_CAST")
                    val links = ctx.arguments()[8] as List<CommonConfirmDialog.CustomLinkAction>
                    capturedLinkNames = links.map { it.name }
                    val checked = com.intellij.ui.components.JBCheckBox().apply { isSelected = true }
                    Mockito.`when`(dialog.checkBox).thenReturn(checked)
                    Mockito.`when`(dialog.showAndGet()).thenReturn(false)
                    Mockito.`when`(dialog.isClickCloseButton).thenReturn(false)
                    Mockito.`when`(dialog.isClickLeftButton).thenReturn(false)
                    Mockito.`when`(dialog.isClickLinkButton).thenReturn(true)
                }.use {
                    Assert.assertEquals(
                        CacheSwitchBackupConfirmResult.RETRY_AFTER_MANAGE,
                        handler.confirmBackupOnCompileCommandChange(multiEvictInfo),
                    )
                }
                Assert.assertTrue("Expected plural eviction text: $capturedContent", capturedContent.contains("replace 4 oldest snapshots"))
                Assert.assertTrue("Expected overflow indicator: $capturedContent", capturedContent.contains("+1 more"))
                Assert.assertFalse("Redundant trailing Manage/Settings sentence must be omitted: $capturedContent", capturedContent.contains("Manage snapshots below"))
                Assert.assertEquals(listOf("Manage snapshots…"), capturedLinkNames)
                Mockito.verify(controller).openCacheSnapshotManager(allowSaveCurrent = false)
                Assert.assertEquals(
                    "Clicking Manage snapshots link must not persist rememberChoice",
                    oldPolicy,
                    com.sickworm.intellij.jugg.ide.bean.JuggSettings.cacheBackupOnCompileCommandChange,
                )

                // 2. When quotaBlocked is true, primary button becomes "Manage snapshots…" (never "Back up")
                //    and negative button becomes "Skip backup".
                val blockedInfo = multiEvictInfo.copy(
                    quotaBlocked = true,
                    quotaBlockedReason = "per-project snapshot limit (5) is full with active snapshots",
                    evictedSnapshotLabels = emptyList(),
                )
                var blockedOk = ""
                var blockedNeg = ""
                var blockedLeft = ""
                var blockedShowDoNotAsk = true
                Mockito.mockConstruction(CommonConfirmDialog::class.java) { dialog, ctx ->
                    blockedOk = ctx.arguments()[2] as String
                    blockedNeg = ctx.arguments()[3] as String
                    blockedLeft = ctx.arguments()[5] as String
                    blockedShowDoNotAsk = ctx.arguments()[6] as Boolean
                    Mockito.`when`(dialog.showAndGet()).thenReturn(true)
                }.use {
                    Assert.assertEquals(
                        CacheSwitchBackupConfirmResult.RETRY_AFTER_MANAGE,
                        handler.confirmBackupOnCompileCommandChange(blockedInfo),
                    )
                }
                Assert.assertEquals("Manage snapshots…", blockedOk)
                Assert.assertEquals("Skip backup", blockedNeg)
                Assert.assertEquals("Cancel", blockedLeft)
                Assert.assertFalse("Quota-blocked dialog must hide Remember choice checkbox", blockedShowDoNotAsk)
                Mockito.verify(controller, Mockito.times(2)).openCacheSnapshotManager(allowSaveCurrent = false)

                Mockito.mockConstruction(CommonConfirmDialog::class.java) { dialog, _ ->
                    Mockito.`when`(dialog.showAndGet()).thenReturn(false)
                    Mockito.`when`(dialog.isClickCloseButton).thenReturn(false)
                    Mockito.`when`(dialog.isClickLeftButton).thenReturn(false)
                }.use {
                    Assert.assertEquals(
                        CacheSwitchBackupConfirmResult.SKIP,
                        handler.confirmBackupOnCompileCommandChange(blockedInfo),
                    )
                }
            }

            // 3. Auto-mode eviction & quota-blocked notifications record structured Control Panel actions.
            handler.notifyCacheBackupEvicted(
                savedLabel = "feature/pay",
                evictedLabels = listOf("old-branch"),
                currentCount = 5,
                maxCount = 5,
            )
            handler.notifyCacheBackupQuotaBlocked(
                reason = "per-project snapshot limit (5) is full with active snapshots",
                currentCount = 5,
                maxCount = 5,
            )
            Mockito.verify(controller).recordUserAction(
                "Backed up feature/pay. Removed oldest cache: old-branch (limit 5/5).",
                "Cache snapshot replaced",
                com.sickworm.intellij.jugg.ide.controlpanel.JuggEvent.Status.SUCCEEDED,
            )
            Mockito.verify(controller).recordUserAction(
                "Cache snapshot quota is full (5/5: per-project snapshot limit (5) is full with active snapshots). " +
                    "Remove an older snapshot or increase the limit in Settings to resume automatic backups.",
                "Cache backup skipped",
                com.sickworm.intellij.jugg.ide.controlpanel.JuggEvent.Status.FAILED,
            )
        } finally {
            if (oldPolicy == com.sickworm.intellij.jugg.ide.bean.JuggSettings.CACHE_BACKUP_ASK) {
                com.sickworm.intellij.jugg.ide.bean.JuggSettingsEditor().reset("cacheBackupOnCompileCommandChange")
            } else {
                com.sickworm.intellij.jugg.ide.bean.JuggSettingsEditor().set("cacheBackupOnCompileCommandChange", oldPolicy)
            }
        }
    }

    @Test
    fun `TooManyChangesConfirmDialog renders file count card, top modules, and explicit cancel without file points jargon`() {
        val mixedInfo = TooManyChangesInfo(
            javaFileCount = 6,
            kotlinFileCount = 62,
            moduleCount = 6,
            exceededByModules = false,
            topModules = listOf(
                ":app" to 42,
                ":feature:pay" to 12,
                ":core:ui" to 6,
                ":core:net" to 4,
                ":core:base" to 2,
                ":core:util" to 2,
            ),
        )
        val mixedHtml = com.sickworm.intellij.jugg.ide.ui.TooManyChangesConfirmDialog.buildContent(mixedInfo)
        Assert.assertTrue("Expected card table layout: $mixedHtml", mixedHtml.contains("<table"))
        Assert.assertTrue("Expected total file count: $mixedHtml", mixedHtml.contains("68 files"))
        Assert.assertTrue("Expected Kotlin/Java breakdown: $mixedHtml", mixedHtml.contains("62 Kotlin, 6 Java"))
        Assert.assertTrue("Expected module count: $mixedHtml", mixedHtml.contains("6 modules"))
        Assert.assertTrue("Expected top modules preview: $mixedHtml", mixedHtml.contains(":app") && mixedHtml.contains("(42)"))
        Assert.assertTrue("Expected overflow indicator for >4 modules: $mixedHtml", mixedHtml.contains("+2 more"))
        Assert.assertFalse("Must not expose File points jargon: $mixedHtml", mixedHtml.contains("point", ignoreCase = true))

        val kotlinOnlyModuleInfo = TooManyChangesInfo(
            javaFileCount = 0,
            kotlinFileCount = 26,
            moduleCount = 26,
            exceededByModules = true,
            topModules = listOf(":mod1" to 1, ":mod2" to 1),
        )
        val moduleHtml = com.sickworm.intellij.jugg.ide.ui.TooManyChangesConfirmDialog.buildContent(kotlinOnlyModuleInfo)
        Assert.assertTrue("Expected Kotlin-only file wording: $moduleHtml", moduleHtml.contains("26 Kotlin files"))
        Assert.assertTrue("Expected module-exceeded headline: $moduleHtml", moduleHtml.contains("across this many modules"))

        // Verify dialog exposes Fallback to Gradle (default), Cancel, and Continue incremental compile (with countdown space) and disposes cleanly.
        lateinit var dialog: com.sickworm.intellij.jugg.ide.ui.TooManyChangesConfirmDialog
        var buttonTexts = emptyList<String>()
        SwingUtilities.invokeAndWait {
            dialog = com.sickworm.intellij.jugg.ide.ui.TooManyChangesConfirmDialog(
                titleArg = "Too many changes for incremental compile",
                content = mixedHtml,
                fallbackButtonText = "Fallback to Gradle",
                continueButtonText = "Continue incremental compile",
            )
            var root: java.awt.Component = dialog.contentPane
            while (root.parent != null) root = root.parent
            fun collectButtons(c: java.awt.Component): List<String> {
                val out = mutableListOf<String>()
                if (c is javax.swing.AbstractButton) out += c.text.orEmpty()
                if (c is java.awt.Container) c.components.forEach { out += collectButtons(it) }
                return out
            }
            buttonTexts = collectButtons(root)
            com.intellij.openapi.util.Disposer.dispose(dialog.disposable)
        }
        Assert.assertTrue("Expected Fallback to Gradle button: $buttonTexts", buttonTexts.contains("Fallback to Gradle"))
        Assert.assertTrue("Expected explicit Cancel button: $buttonTexts", buttonTexts.contains("Cancel"))
        Assert.assertTrue(
            "Expected spaced countdown label: $buttonTexts",
            buttonTexts.any { it.startsWith("Continue incremental compile (") },
        )
    }
}
