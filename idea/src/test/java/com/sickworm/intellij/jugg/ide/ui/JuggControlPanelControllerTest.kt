package com.sickworm.intellij.jugg.ide.ui

import com.android.ddmlib.IDevice
import com.sickworm.intellij.jugg.deploy.run.LegacyDeviceAdapter
import com.intellij.execution.RunManager
import com.intellij.openapi.project.Project
import com.sickworm.intellij.jugg.JuggManager
import com.sickworm.intellij.jugg.deploy.DeployFileManager
import com.sickworm.intellij.jugg.deploy.IDeployHistoryManager
import com.sickworm.intellij.jugg.deploy.IDeployTargetManager
import com.sickworm.intellij.jugg.ide.bean.JuggSettings
import com.sickworm.intellij.jugg.mock.TestGlobal
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.mockito.Mockito
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.swing.SwingUtilities

class JuggControlPanelControllerTest {
    @get:org.junit.Rule
    val temporaryFolder = org.junit.rules.TemporaryFolder()

    private val scopeJob = Job()
    private val scope = CoroutineScope(scopeJob + Dispatchers.IO)
    private val queryStarted = CountDownLatch(1)
    private val releaseQuery = CountDownLatch(1)
    private val queryCount = AtomicInteger()
    private val targetManager = Mockito.mock(IDeployTargetManager::class.java)
    private lateinit var controller: JuggControlPanelController
    private var oldCompatRecords = ""

    @Before
    fun setUp() {
        TestGlobal.init()
        oldCompatRecords = JuggSettings.deviceCompatRecordJson
        JuggSettings.deviceCompatRecordJson = "[]"
        val project = Mockito.mock(Project::class.java)
        Mockito.doReturn(Mockito.mock(RunManager::class.java)).`when`(project).getService(RunManager::class.java)
        val manager = Mockito.mock(JuggManager::class.java)
        Mockito.`when`(manager.coroutineContext).thenReturn(scope.coroutineContext)
        val device = Mockito.mock(IDevice::class.java)
        Mockito.`when`(device.getProperty("ro.product.manufacturer")).thenReturn("Google")
        Mockito.`when`(device.getProperty("ro.product.model")).thenReturn("Pixel 8")
        Mockito.`when`(targetManager.getDeviceNameList()).thenReturn("Pixel 8")
        Mockito.`when`(targetManager.getConnectedDevices()).thenReturn(listOf(LegacyDeviceAdapter(device)))
        controller = JuggControlPanelController(
            project = project,
            manager = manager,
            deployTargetManager = targetManager,
            deployHistoryManager = Mockito.mock(IDeployHistoryManager::class.java),
            deployFileManager = Mockito.mock(DeployFileManager::class.java),
            logger = TestGlobal.logger,
        )
    }

    @After
    fun tearDown() {
        releaseQuery.countDown()
        awaitDeviceRefresh()
        scope.cancel()
        SwingUtilities.invokeAndWait {}
        JuggSettings.deviceCompatRecordJson = oldCompatRecords
    }

    @Test
    fun `file manager preserves checkbox edits across search and refresh until confirmation`() {
        val project = Mockito.mock(Project::class.java)
        val dialogController = Mockito.mock(JuggControlPanelController::class.java)
        val root = temporaryFolder.newFolder("main")
        val first = java.io.File(root, "First.kt").apply { writeText("class First") }
        val second = java.io.File(root, "Second.kt").apply { writeText("class Second") }
        val third = java.io.File(root, "Third.kt").apply { writeText("class Third") }
        fun changed(file: java.io.File) = com.sickworm.intellij.jugg.project.change.ChangedFile(
            com.sickworm.intellij.jugg.compiler.CompileFile.Type.Kotlin, file, root,
            com.sickworm.intellij.jugg.project.info.ModuleInfo.virtualModule)
        val initial = listOf(changed(first), changed(second))
        Mockito.`when`(dialogController.fileChangeCandidates()).thenReturn(initial)
        Mockito.`when`(dialogController.selectedFilePaths()).thenReturn(setOf(first.absolutePath))
        val captured = mutableListOf<Set<String>>()
        Mockito.`when`(dialogController.applyFileSelection(Mockito.anyList(), Mockito.anySet())).thenAnswer {
            captured.add(it.getArgument<Set<String>>(1).toSet())
            true
        }
        Mockito.doAnswer {
            Mockito.`when`(dialogController.fileChangeCandidates()).thenReturn(initial + changed(third))
            Mockito.`when`(dialogController.selectedFilePaths()).thenReturn(setOf(first.absolutePath, third.absolutePath))
            it.getArgument<(Boolean) -> Unit>(0).invoke(true)
            null
        }.`when`(dialogController).refreshFileChanges(org.mockito.kotlin.any())
        second.setLastModified(System.currentTimeMillis() - 305_000)
        third.setLastModified(System.currentTimeMillis() - 3_605_000)
        SwingUtilities.invokeAndWait { withFileIcons { exerciseFileSelection(dialogController, captured) } }
        assertEquals(listOf(setOf(second.absolutePath, third.absolutePath)), captured)
    }

    @Test
    fun `double clicking a file keeps the dialog and checkbox edits open until confirmation`() {
        val controller = Mockito.mock(JuggControlPanelController::class.java)
        val source = temporaryFolder.newFile("Open.kt")
        val changed = com.sickworm.intellij.jugg.project.change.ChangedFile(
            com.sickworm.intellij.jugg.compiler.CompileFile.Type.Kotlin, source, temporaryFolder.root,
            com.sickworm.intellij.jugg.project.info.ModuleInfo.virtualModule)
        Mockito.`when`(controller.fileChangeCandidates()).thenReturn(listOf(changed))
        Mockito.`when`(controller.selectedFilePaths()).thenReturn(emptySet())
        Mockito.`when`(controller.applyFileSelection(Mockito.anyList(), Mockito.anySet())).thenReturn(true)
        SwingUtilities.invokeAndWait { withFileIcons {
            Mockito.mockConstruction(com.intellij.openapi.fileEditor.OpenFileDescriptor::class.java).use { opened ->
                val dialog = FileChangeManagerDialog(Mockito.mock(Project::class.java), controller)
                try {
                    val search = dialog.preferredFocusedComponent
                    val scroll = (search.parent.parent as java.awt.Container).components
                        .filterIsInstance<javax.swing.JScrollPane>().single()
                    val list = scroll.viewport.view as javax.swing.JList<*>
                    list.selectedIndex = 0
                    clickFileRow(list, 1)
                    clickFileRow(list, 100, 2)
                    assertEquals(1, opened.constructed().size)
                    Mockito.verify(opened.constructed().single()).navigate(true)
                    Mockito.verify(controller, Mockito.never()).applyFileSelection(Mockito.anyList(), Mockito.anySet())
                    assertTrue("Navigation must leave the dialog available", !dialog.isDisposed)
                    confirmDialog(dialog)
                    Mockito.verify(controller).applyFileSelection(listOf(changed), setOf(source.absolutePath))
                } finally {
                    com.intellij.openapi.util.Disposer.dispose(dialog.disposable)
                }
            }
        } }
    }

    private fun exerciseFileSelection(
        controller: JuggControlPanelController,
        captured: List<Set<String>>,
    ) {
        val dialog = FileChangeManagerDialog(Mockito.mock(Project::class.java), controller)
        try {
            val search = dialog.preferredFocusedComponent as com.intellij.ui.components.JBTextField
            val scroll = (search.parent.parent as java.awt.Container).components
                .filterIsInstance<javax.swing.JScrollPane>().single()
            @Suppress("UNCHECKED_CAST")
            val list = scroll.viewport.view as javax.swing.JList<com.sickworm.intellij.jugg.ide.controlpanel.JuggEvent.ChangedFileSnapshot>
            search.text = "main"
            assertEquals(0, list.model.size)
            search.text = "Second"
            assertEquals(1, list.model.size)
            list.selectedIndex = 0
            clickFileRow(list, 100)
            assertFileRow(list, 0, false, "5 min")
            clickFileRow(list, 1)
            assertFileRow(list, 0, true, "5 min")
            search.text = "First"
            list.selectedIndex = 0
            clickFileRow(list, 1)
            search.text = ""
            (search.parent as java.awt.Container).components.filterIsInstance<javax.swing.JButton>().single().doClick()
            assertEquals(3, list.model.size)
            list.addSelectionInterval(0, 2)
            assertEquals(1, list.selectedIndices.size)
            list.background = java.awt.Color.WHITE
            list.selectionBackground = java.awt.Color.BLUE
            assertEquals(java.awt.Color.BLUE.rgb, paintedRowBackground(list, 2))
            assertEquals(java.awt.Color.WHITE.rgb, paintedRowBackground(list, 0))
            assertEquals(java.awt.Color.WHITE.rgb, paintedRowBackground(list, 1))
            assertFileRow(list, 0, false, "0 min")
            assertFileRow(list, 1, true, "5 min")
            assertFileRow(list, 2, true, "1h")
            assertTrue(captured.isEmpty())
            confirmDialog(dialog)
        } finally {
            com.intellij.openapi.util.Disposer.dispose(dialog.disposable)
        }
    }

    private fun clickFileRow(list: javax.swing.JList<*>, x: Int, count: Int = 1) {
        list.setSize(600, 400)
        val cell = list.getCellBounds(list.selectedIndex, list.selectedIndex)
        val event = java.awt.event.MouseEvent(list, java.awt.event.MouseEvent.MOUSE_CLICKED,
            System.currentTimeMillis(), 0, x, cell.y + cell.height / 2, count, false, java.awt.event.MouseEvent.BUTTON1)
        list.mouseListeners.forEach { it.mouseClicked(event) }
    }

    private fun paintedRowBackground(
        list: javax.swing.JList<com.sickworm.intellij.jugg.ide.controlpanel.JuggEvent.ChangedFileSnapshot>,
        index: Int,
    ): Int {
        val row = list.cellRenderer.getListCellRendererComponent(list, list.model.getElementAt(index), index,
            list.isSelectedIndex(index), false) as javax.swing.JPanel
        row.setSize(600, 32)
        row.doLayout()
        val image = java.awt.image.BufferedImage(600, 32, java.awt.image.BufferedImage.TYPE_INT_RGB)
        val graphics = image.createGraphics()
        try {
            row.paint(graphics)
        } finally {
            graphics.dispose()
        }
        return image.getRGB(590, 16)
    }

    private fun assertFileRow(
        list: javax.swing.JList<com.sickworm.intellij.jugg.ide.controlpanel.JuggEvent.ChangedFileSnapshot>,
        index: Int,
        checked: Boolean,
        age: String,
    ) {
        val row = list.cellRenderer.getListCellRendererComponent(list, list.model.getElementAt(index), index,
            list.isSelectedIndex(index), false) as javax.swing.JPanel
        assertEquals(checked, row.components.filterIsInstance<javax.swing.JCheckBox>().single().isSelected)
        val label = row.components.filterIsInstance<com.intellij.ui.SimpleColoredComponent>().single()
        assertTrue(label.getCharSequence(false).toString().endsWith(age))
    }

    private fun confirmDialog(dialog: com.intellij.openapi.ui.DialogWrapper) {
        // The headless peer has no root pane; invoke the platform's standard confirmation action.
        val getter = com.intellij.openapi.ui.DialogWrapper::class.java.getDeclaredMethod("getOKAction")
        getter.isAccessible = true
        val action = getter.invoke(dialog) as javax.swing.Action
        action.actionPerformed(java.awt.event.ActionEvent(dialog, 0, "confirm"))
    }

    private fun withFileIcons(action: () -> Unit) {
        val fs = Mockito.mock(com.intellij.openapi.vfs.LocalFileSystem::class.java)
        val file = Mockito.mock(com.intellij.openapi.vfs.VirtualFile::class.java)
        val type = Mockito.mock(com.intellij.openapi.fileTypes.FileType::class.java)
        Mockito.`when`(fs.findFileByPath(org.mockito.kotlin.any())).thenReturn(file)
        Mockito.`when`(file.fileType).thenReturn(type)
        Mockito.`when`(type.icon).thenReturn(javax.swing.ImageIcon())
        Mockito.mockStatic(com.intellij.openapi.vfs.LocalFileSystem::class.java).use { mocked ->
            mocked.`when`<com.intellij.openapi.vfs.LocalFileSystem> {
                com.intellij.openapi.vfs.LocalFileSystem.getInstance()
            }.thenReturn(fs)
            action()
        }
    }

    @Test
    fun `panel refresh stays responsive while selected devices are unavailable`() {
        Mockito.`when`(targetManager.getDeviceNameList()).thenAnswer {
            waitForDevices()
            "Pixel 8"
        }

        assertResponsiveRefresh { controller.refresh() }
    }

    @Test
    fun `settings refresh stays responsive while connected devices are unavailable`() {
        val devices = targetManager.getConnectedDevices()
        Mockito.`when`(targetManager.getConnectedDevices()).thenAnswer {
            waitForDevices()
            devices
        }

        assertResponsiveRefresh { controller.refreshSettings() }
    }

    @Test
    fun `cleared panel ignores a pending device result`() {
        Mockito.`when`(targetManager.getDeviceNameList()).thenAnswer {
            waitForDevices()
            "Pixel 8"
        }
        val uiReturned = CountDownLatch(1)
        SwingUtilities.invokeLater {
            controller.refresh()
            uiReturned.countDown()
        }
        assertTrue(queryStarted.await(5, TimeUnit.SECONDS))
        assertTrue("The UI must not wait for devices", uiReturned.await(2, TimeUnit.SECONDS))
        SwingUtilities.invokeAndWait { controller.clear() }

        releaseQuery.countDown()
        awaitDeviceRefresh()
        SwingUtilities.invokeAndWait {}

        assertTrue(controller.model.snapshot().context.devices.isEmpty())
        assertTrue(controller.model.snapshot().settings.forceCompatDevices.isEmpty())
    }

    @Test
    fun `selected device API failure preserves connected devices and manager scope`() {
        Mockito.`when`(targetManager.getDeviceNameList()).thenThrow(NoClassDefFoundError("Unavailable device API"))

        SwingUtilities.invokeAndWait { controller.refreshSettings() }
        awaitDeviceRefresh()
        SwingUtilities.invokeAndWait {}

        assertTrue(scopeJob.isActive)
        assertEquals(listOf("Google Pixel 8"), controller.model.snapshot().settings.forceCompatDevices.map { it.displayName })
    }

    @Test
    fun `connected device API failure preserves selected devices and manager scope`() {
        Mockito.`when`(targetManager.getConnectedDevices()).thenThrow(NoClassDefFoundError("Unavailable bridge API"))

        SwingUtilities.invokeAndWait { controller.refreshSettings() }
        awaitDeviceRefresh()
        SwingUtilities.invokeAndWait {}

        assertTrue(scopeJob.isActive)
        assertEquals(listOf("Pixel 8"), controller.model.snapshot().context.devices)
        assertTrue(controller.model.snapshot().settings.forceCompatDevices.isEmpty())
    }

    @Test
    fun `cache snapshot settings update persisted JuggSettings and panel model`() {
        val oldPolicy = JuggSettings.cacheBackupOnCompileCommandChange
        val oldMaxCount = JuggSettings.maxCacheSnapshotsPerProject
        val oldMaxSize = JuggSettings.maxCacheSnapshotSizeGiB
        try {
            controller.updateSettingValue("cacheBackupOnCompileCommandChange", "Back up cache when switching branch or compile command", "auto")
            controller.updateSettingValue("maxCacheSnapshotsPerProject", "Maximum cache snapshots per project", "7")
            controller.updateSettingValue("maxCacheSnapshotSizeGiB", "Maximum cache snapshot size (GiB)", "20")

            assertEquals("auto", JuggSettings.cacheBackupOnCompileCommandChange)
            assertEquals(7, JuggSettings.maxCacheSnapshotsPerProject)
            assertEquals(20, JuggSettings.maxCacheSnapshotSizeGiB)
            val snapshotSettings = controller.model.snapshot().settings
            assertEquals("auto", snapshotSettings.cacheBackupOnCompileCommandChange)
            assertEquals(7, snapshotSettings.maxCacheSnapshotsPerProject)
            assertEquals(20, snapshotSettings.maxCacheSnapshotSizeGiB)
        } finally {
            JuggSettings.cacheBackupOnCompileCommandChange = oldPolicy
            JuggSettings.maxCacheSnapshotsPerProject = oldMaxCount
            JuggSettings.maxCacheSnapshotSizeGiB = oldMaxSize
        }
    }

    @Test
    fun `cache snapshots settings group exposes Back up now and Manage links wired to controller`() {
        val mockController = Mockito.mock(JuggControlPanelController::class.java)
        val model = com.sickworm.intellij.jugg.ide.controlpanel.JuggControlPanelModel()
        SwingUtilities.invokeAndWait {
            val panel = JuggControlPanel(Mockito.mock(Project::class.java), model, mockController)
            try {
                val group = findComponentByName(panel, "settings.group.cacheSnapshots")
                assertTrue("Cache snapshots settings group must exist", group != null)
                val links = findActionLinks(group!!)
                val backUpLink = links.firstOrNull { it.text == "Back up now…" }
                val manageLink = links.firstOrNull { it.text == "Manage…" }
                assertTrue("Back up now… ActionLink must exist in Cache snapshots group", backUpLink != null)
                assertTrue("Manage… ActionLink must exist in Cache snapshots group", manageLink != null)
                backUpLink!!.doClick()
                manageLink!!.doClick()
                Mockito.verify(mockController).backupCurrentCacheSnapshot()
                Mockito.verify(mockController).manageCacheSnapshots()
            } finally {
                com.intellij.openapi.util.Disposer.dispose(panel)
            }
        }
    }

    @Test
    fun `cache snapshot manager dialog loads list then calculates folder sizes asynchronously and supports save and delete`() {
        val rootDir = temporaryFolder.newFolder("cache-snapshots")
        val snapDir1 = java.io.File(rootDir, "repoA/slot1/snap_20261224000001_aaaaaaaa").apply { mkdirs() }
        val snapDir2 = java.io.File(rootDir, "repoB/slot2/snap_20261224000002_bbbbbbbb").apply { mkdirs() }
        val snap1 = com.sickworm.intellij.jugg.project.runtime.ManagedCacheSnapshot(
            id = "snap_20261224000001_aaaaaaaa",
            projectKey = "repoA_1111",
            projectDir = "/work/repoA",
            gitCommonDir = "/work/repoA/.git",
            isCurrentProject = true,
            projectExists = true,
            name = "release-old",
            isProtected = false,
            branchName = "main",
            headCommit = "1234567890abcdef",
            fullBuildCommit = "1234567890abcdef",
            appModuleName = "app",
            buildVariant = "freeDebug",
            buildTarget = "APP",
            compileCommand = "./gradlew :app:assembleFreeDebug",
            savedAt = 1_700_000_000_000L,
            lastUsedAt = 1_700_000_000_000L,
            indexedSizeBytes = 2048L,
            snapshotDir = snapDir1,
        )
        val snap2 = com.sickworm.intellij.jugg.project.runtime.ManagedCacheSnapshot(
            id = "snap_20261224000002_bbbbbbbb",
            projectKey = "repoB_2222",
            projectDir = "/work/repoB",
            gitCommonDir = "/work/repoB/.git",
            isCurrentProject = false,
            projectExists = false,
            name = "release-cut",
            isProtected = true,
            branchName = "release/1.0",
            headCommit = "abcdef1234567890",
            fullBuildCommit = "abcdef1234567890",
            appModuleName = "app",
            buildVariant = "proDebug",
            buildTarget = "APP",
            compileCommand = "./gradlew :app:assembleProDebug",
            savedAt = 1_700_000_000_000L,
            lastUsedAt = 1_700_000_000_000L,
            indexedSizeBytes = 4096L,
            snapshotDir = snapDir2,
        )
        val initialInventory = com.sickworm.intellij.jugg.project.runtime.ManagedCacheSnapshotInventory(
            snapshotsRootDir = rootDir,
            snapshots = listOf(snap1, snap2),
            pendingCleanupDirs = emptyList(),
            maxSnapshotsPerProject = 3,
            maxTotalSizeGiB = 10,
        )

        val sizeStarted = CountDownLatch(1)
        val releaseSize = CountDownLatch(1)
        val dialogController = Mockito.mock(JuggControlPanelController::class.java)
        Mockito.`when`(dialogController.loadCacheSnapshotInventory()).thenReturn(initialInventory)
        Mockito.`when`(dialogController.measureCacheSnapshotDirBytes(snapDir1)).thenAnswer {
            sizeStarted.countDown()
            releaseSize.await(5, TimeUnit.SECONDS)
            2L * 1024L * 1024L
        }
        Mockito.`when`(dialogController.measureCacheSnapshotDirBytes(snapDir2)).thenReturn(3L * 1024L * 1024L)
        Mockito.`when`(dialogController.dropCacheSnapshot(snap2.id)).thenReturn(
            com.sickworm.intellij.jugg.project.runtime.CacheOperationResult(
                isSuccess = false,
                outcome = "failed",
                reason = "snapshotBusy",
                message = "Snapshot ${snap2.id} is currently being saved or restored.",
            ),
        )
        Mockito.`when`(dialogController.dropCacheSnapshot(snap1.id)).thenReturn(
            com.sickworm.intellij.jugg.project.runtime.CacheOperationResult(
                isSuccess = true,
                outcome = "dropped",
                message = "Dropped snapshot ${snap1.id}.",
            ),
        )
        Mockito.`when`(dialogController.saveCacheSnapshot("manual-base")).thenReturn(
            com.sickworm.intellij.jugg.project.runtime.CacheOperationResult(
                isSuccess = true,
                outcome = "saved",
                message = "Saved snapshot snap_new.",
            ),
        )

        lateinit var dialog: CacheSnapshotManagerDialog
        lateinit var dialogRoot: java.awt.Component
        SwingUtilities.invokeAndWait {
            dialog = CacheSnapshotManagerDialog(Mockito.mock(Project::class.java), dialogController)
            dialogRoot = topAncestor(dialog.preferredFocusedComponent)
        }
        try {
            assertTrue("Async directory size measurement must start in background", sizeStarted.await(5, TimeUnit.SECONDS))
            waitForUiCondition("Initial list should render before size calculation finishes") {
                val summary = findLabelText(dialogRoot, "cacheSnapshots.summary")
                val sizeText = findLabelText(dialogRoot, "cacheSnapshots.size.${snap1.id}")
                summary.contains("2 snapshots") && summary.contains("2 repositories") && sizeText == "Calculating…"
            }

            releaseSize.countDown()
            waitForUiCondition("Measured sizes and total should update asynchronously") {
                val summary = findLabelText(dialogRoot, "cacheSnapshots.summary")
                val size1 = findLabelText(dialogRoot, "cacheSnapshots.size.${snap1.id}")
                val size2 = findLabelText(dialogRoot, "cacheSnapshots.size.${snap2.id}")
                size1 == "2.0 MiB" && size2 == "3.0 MiB" && summary.contains("5.0 MiB")
            }

            // Failed delete (snapshotBusy) keeps the row and reports the error cleanly.
            SwingUtilities.invokeAndWait {
                Mockito.mockConstruction(CommonConfirmDialog::class.java) { confirmDialog, _ ->
                    Mockito.`when`(confirmDialog.showAndGet()).thenReturn(true)
                }.use {
                    findButtonByName(dialogRoot, "cacheSnapshots.delete.${snap2.id}")!!.doClick()
                }
            }
            waitForUiCondition("Busy delete must report error and keep row") {
                findLabelText(dialogRoot, "cacheSnapshots.status").contains("currently being saved or restored") &&
                    findButtonByName(dialogRoot, "cacheSnapshots.delete.${snap2.id}") != null
            }

            // Successful delete removes the row and updates summary count and total size.
            SwingUtilities.invokeAndWait {
                Mockito.mockConstruction(CommonConfirmDialog::class.java) { confirmDialog, _ ->
                    Mockito.`when`(confirmDialog.showAndGet()).thenReturn(true)
                }.use {
                    findButtonByName(dialogRoot, "cacheSnapshots.delete.${snap1.id}")!!.doClick()
                }
            }
            waitForUiCondition("Successful delete must remove row and reduce summary") {
                val summary = findLabelText(dialogRoot, "cacheSnapshots.summary")
                findButtonByName(dialogRoot, "cacheSnapshots.delete.${snap1.id}") == null &&
                    summary.contains("1 snapshot") && summary.contains("3.0 MiB")
            }

            // Save current baseline triggers controller.saveCacheSnapshot via SaveCacheSnapshotDialog and reloads inventory.
            SwingUtilities.invokeAndWait {
                Mockito.mockConstruction(SaveCacheSnapshotDialog::class.java) { saveDialog, _ ->
                    Mockito.`when`(saveDialog.showAndGet()).thenReturn(true)
                    Mockito.`when`(saveDialog.snapshotName).thenReturn("manual-base")
                }.use {
                    findButtonByName(dialogRoot, "cacheSnapshots.saveCurrent")!!.doClick()
                }
            }
            waitForUiCondition("Save current must display saved message") {
                findLabelText(dialogRoot, "cacheSnapshots.status").contains("Saved snapshot snap_new")
            }
            Mockito.verify(dialogController).saveCacheSnapshot("manual-base")
        } finally {
            releaseSize.countDown()
            SwingUtilities.invokeAndWait {
                com.intellij.openapi.util.Disposer.dispose(dialog.disposable)
            }
        }
    }

    @Test
    fun `cache snapshot manager shows project slot quota, next-to-evict badge, inline limit update, and disabled save in switch mode`() {
        val rootDir = temporaryFolder.newFolder("cache-snapshots-quota-ui")
        val dirOld = java.io.File(rootDir, "repoA/s1/snap_20261224000001_aaaaaaaa").apply { mkdirs() }
        val dirNew = java.io.File(rootDir, "repoA/s2/snap_20261224000002_bbbbbbbb").apply { mkdirs() }
        val snapOld = com.sickworm.intellij.jugg.project.runtime.ManagedCacheSnapshot(
            id = "snap_20261224000001_aaaaaaaa",
            projectKey = "repoA_1111",
            projectDir = "/work/repoA",
            gitCommonDir = "/work/repoA/.git",
            isCurrentProject = true,
            projectExists = true,
            name = "release-old",
            isProtected = false,
            branchName = "main",
            headCommit = "1234567890abcdef",
            fullBuildCommit = "1234567890abcdef",
            appModuleName = "app",
            buildVariant = "freeDebug",
            buildTarget = "APP",
            compileCommand = "./gradlew :app:assembleFreeDebug",
            savedAt = 1_700_000_000_000L,
            lastUsedAt = 1_700_000_000_000L,
            indexedSizeBytes = 1024L,
            snapshotDir = dirOld,
        )
        val snapNew = snapOld.copy(
            id = "snap_20261224000002_bbbbbbbb",
            name = null,
            branchName = "feature/pay",
            savedAt = 1_700_000_010_000L,
            lastUsedAt = 1_700_000_010_000L,
            snapshotDir = dirNew,
        )
        val inventory = com.sickworm.intellij.jugg.project.runtime.ManagedCacheSnapshotInventory(
            snapshotsRootDir = rootDir,
            snapshots = listOf(snapNew, snapOld),
            pendingCleanupDirs = emptyList(),
            maxSnapshotsPerProject = 2,
            maxTotalSizeGiB = 10,
        )
        val dialogController = Mockito.mock(JuggControlPanelController::class.java)
        Mockito.`when`(dialogController.loadCacheSnapshotInventory()).thenReturn(inventory)
        Mockito.`when`(dialogController.measureCacheSnapshotDirBytes(dirOld)).thenReturn(1024L)
        Mockito.`when`(dialogController.measureCacheSnapshotDirBytes(dirNew)).thenReturn(1024L)

        lateinit var dialog: CacheSnapshotManagerDialog
        lateinit var dialogRoot: java.awt.Component
        SwingUtilities.invokeAndWait {
            dialog = CacheSnapshotManagerDialog(
                dialogProject = Mockito.mock(Project::class.java),
                controller = dialogController,
                allowSaveCurrent = false,
            )
            dialogRoot = topAncestor(dialog.preferredFocusedComponent)
        }
        try {
            waitForUiCondition("Manager should display 2/2 project quota and mark oldest unprotected snapshot as Next to evict") {
                val summary = findLabelText(dialogRoot, "cacheSnapshots.summary")
                val nextEvictBadge = findComponentByName(dialogRoot, "cacheSnapshots.nextEvict.${snapOld.id}")
                val saveBtn = findButtonByName(dialogRoot, "cacheSnapshots.saveCurrent")
                summary.contains("This project: 2/2") &&
                    nextEvictBadge != null &&
                    findComponentByName(dialogRoot, "cacheSnapshots.nextEvict.${snapNew.id}") == null &&
                    saveBtn?.isEnabled == false
            }

            // Raising the inline max-per-project spinner persists the setting, updates summary to 2/3, and clears Next to evict.
            SwingUtilities.invokeAndWait {
                val spinner = findComponentByName(dialogRoot, "cacheSnapshots.maxPerProject") as javax.swing.JSpinner
                spinner.value = 3
            }
            waitForUiCondition("Raising limit inline should update summary and clear Next to evict badge") {
                val summary = findLabelText(dialogRoot, "cacheSnapshots.summary")
                summary.contains("This project: 2/3") &&
                    findComponentByName(dialogRoot, "cacheSnapshots.nextEvict.${snapOld.id}") == null
            }
            Mockito.verify(dialogController).updateSettingValue(
                "maxCacheSnapshotsPerProject",
                "Maximum cache snapshots per project",
                "3",
            )
        } finally {
            SwingUtilities.invokeAndWait {
                com.intellij.openapi.util.Disposer.dispose(dialog.disposable)
            }
        }
    }

    @Test
    fun `save cache snapshot dialog previews eviction and blocks saving when quota is full`() {
        val dialogController = Mockito.mock(JuggControlPanelController::class.java)
        Mockito.`when`(dialogController.assessCacheSnapshotSave(null)).thenReturn(
            com.sickworm.intellij.jugg.project.runtime.ManualSaveAssessment(
                isExportable = true,
                currentProjectSnapshotCount = 5,
                maxSnapshotsPerProject = 5,
                willEvictByCount = true,
                evictedSnapshotLabels = listOf("main · :app:assembleDebug"),
                quotaBlocked = false,
            ),
        )
        Mockito.`when`(dialogController.assessCacheSnapshotSave("pinned")).thenReturn(
            com.sickworm.intellij.jugg.project.runtime.ManualSaveAssessment(
                isExportable = true,
                currentProjectSnapshotCount = 5,
                maxSnapshotsPerProject = 5,
                willEvictByCount = true,
                quotaBlocked = true,
                quotaBlockedReason = "per-project snapshot limit (5) is full with active snapshots",
            ),
        )

        lateinit var dialog: SaveCacheSnapshotDialog
        lateinit var dialogRoot: java.awt.Component
        SwingUtilities.invokeAndWait {
            dialog = SaveCacheSnapshotDialog(
                dialogProject = Mockito.mock(Project::class.java),
                controller = dialogController,
                onManageSnapshots = {},
            )
            dialogRoot = topAncestor(dialog.preferredFocusedComponent)
        }
        try {
            waitForUiCondition("Default assessment should warn about eviction and enable Save and replace") {
                val pane = findComponentByName(dialogRoot, "saveCacheSnapshot.notice") as? javax.swing.JTextPane
                val notice = pane?.document?.let { it.getText(0, it.length) }.orEmpty()
                val manageVisible = findComponentByName(dialogRoot, "saveCacheSnapshot.manage")?.isVisible == true
                val okButton = findButtons(dialogRoot).firstOrNull { it.text == "Save and replace" }
                notice.contains("Cache snapshot limit reached (5/5)") &&
                    notice.contains("main · :app:assembleDebug") &&
                    manageVisible &&
                    dialog.isOKActionEnabled &&
                    okButton != null
            }

            // Typing a name that triggers quotaBlocked disables OK action and shows quota-full message.
            SwingUtilities.invokeAndWait {
                val nameField = findComponentByName(dialogRoot, "saveCacheSnapshot.name") as javax.swing.JTextField
                nameField.text = "pinned"
            }
            waitForUiCondition("Quota-blocked assessment should disable OK button") {
                val pane = findComponentByName(dialogRoot, "saveCacheSnapshot.notice") as? javax.swing.JTextPane
                val notice = pane?.document?.let { it.getText(0, it.length) }.orEmpty()
                notice.contains("quota is full") && !dialog.isOKActionEnabled
            }
        } finally {
            SwingUtilities.invokeAndWait {
                com.intellij.openapi.util.Disposer.dispose(dialog.disposable)
            }
        }
    }

    @Test
    fun `backupCurrentCacheSnapshot saves named baseline asynchronously and records user action`() {
        val project = Mockito.mock(Project::class.java)
        val manager = Mockito.mock(JuggManager::class.java)
        Mockito.`when`(manager.coroutineContext).thenReturn(scope.coroutineContext)
        val saveCalled = CountDownLatch(1)
        Mockito.`when`(manager.saveCacheSnapshot("manual-base")).thenAnswer {
            saveCalled.countDown()
            com.sickworm.intellij.jugg.project.runtime.CacheOperationResult(
                isSuccess = true,
                outcome = "saved",
                message = "Saved snapshot snap_new.",
            )
        }
        val backupController = JuggControlPanelController(
            project = project,
            manager = manager,
            deployTargetManager = targetManager,
            deployHistoryManager = Mockito.mock(IDeployHistoryManager::class.java),
            deployFileManager = Mockito.mock(DeployFileManager::class.java),
            logger = TestGlobal.logger,
        )
        SwingUtilities.invokeAndWait {
            Mockito.mockConstruction(SaveCacheSnapshotDialog::class.java) { saveDialog, _ ->
                Mockito.`when`(saveDialog.showAndGet()).thenReturn(true)
                Mockito.`when`(saveDialog.snapshotName).thenReturn("manual-base")
            }.use {
                backupController.backupCurrentCacheSnapshot()
            }
        }
        assertTrue("saveCacheSnapshot must run asynchronously", saveCalled.await(5, TimeUnit.SECONDS))
        val deadline = System.currentTimeMillis() + 5_000L
        while (System.currentTimeMillis() < deadline &&
            backupController.model.snapshot().recentEvents.none { it.title == "Save cache snapshot" }
        ) {
            Thread.sleep(25)
        }
        val event = backupController.model.snapshot().recentEvents.firstOrNull { it.title == "Save cache snapshot" }
        assertTrue("Save user action should be recorded", event != null && event.detail == "manual-base (saved)")
        Mockito.verify(manager).saveCacheSnapshot("manual-base")
    }

    @Test
    fun `cache snapshot manager dialog cancels in-flight size scan on dispose`() {
        val rootDir = temporaryFolder.newFolder("cache-snapshots-cancel")
        val snapDir = java.io.File(rootDir, "repoA/slot1/snap_20261224000003_cccccccc").apply { mkdirs() }
        val snap = com.sickworm.intellij.jugg.project.runtime.ManagedCacheSnapshot(
            id = "snap_20261224000003_cccccccc",
            projectKey = "repoA_3333",
            projectDir = "/work/repoA",
            gitCommonDir = "/work/repoA/.git",
            isCurrentProject = true,
            projectExists = true,
            name = "release-old",
            isProtected = false,
            branchName = "main",
            headCommit = "1234567890abcdef",
            fullBuildCommit = "1234567890abcdef",
            appModuleName = "app",
            buildVariant = "debug",
            buildTarget = "APP",
            compileCommand = "./gradlew :app:assembleDebug",
            savedAt = 1_700_000_000_000L,
            lastUsedAt = 1_700_000_000_000L,
            indexedSizeBytes = 1024L,
            snapshotDir = snapDir,
        )
        val scanStarted = CountDownLatch(1)
        val scanInterrupted = CountDownLatch(1)
        val dialogController = Mockito.mock(JuggControlPanelController::class.java)
        Mockito.`when`(dialogController.loadCacheSnapshotInventory()).thenReturn(
            com.sickworm.intellij.jugg.project.runtime.ManagedCacheSnapshotInventory(
                snapshotsRootDir = rootDir,
                snapshots = listOf(snap),
                pendingCleanupDirs = emptyList(),
                maxSnapshotsPerProject = 3,
                maxTotalSizeGiB = 10,
            ),
        )
        Mockito.`when`(dialogController.measureCacheSnapshotDirBytes(snapDir)).thenAnswer {
            scanStarted.countDown()
            try {
                Thread.sleep(5_000)
                1024L
            } catch (_: InterruptedException) {
                scanInterrupted.countDown()
                throw kotlinx.coroutines.CancellationException("canceled")
            }
        }

        lateinit var dialog: CacheSnapshotManagerDialog
        SwingUtilities.invokeAndWait {
            dialog = CacheSnapshotManagerDialog(Mockito.mock(Project::class.java), dialogController)
        }
        try {
            assertTrue("Size scan should start asynchronously", scanStarted.await(5, TimeUnit.SECONDS))
            SwingUtilities.invokeAndWait {
                com.intellij.openapi.util.Disposer.dispose(dialog.disposable)
            }
            assertTrue("Disposing the dialog must interrupt in-flight directory size measurement", scanInterrupted.await(5, TimeUnit.SECONDS))
        } finally {
            SwingUtilities.invokeAndWait {
                if (!dialog.isDisposed) {
                    com.intellij.openapi.util.Disposer.dispose(dialog.disposable)
                }
            }
        }
    }

    @Test
    fun `cache snapshot manager dialog finishes size scan when one directory measurement throws`() {
        val rootDir = temporaryFolder.newFolder("cache-snapshots-error")
        val badDir = java.io.File(rootDir, "repoA/slot1/snap_20261224000004_dddddddd").apply { mkdirs() }
        val goodDir = java.io.File(rootDir, "repoB/slot2/snap_20261224000005_eeeeeeee").apply { mkdirs() }
        val badSnap = com.sickworm.intellij.jugg.project.runtime.ManagedCacheSnapshot(
            id = "snap_20261224000004_dddddddd",
            projectKey = "repoA_4444",
            projectDir = "/work/repoA",
            gitCommonDir = "/work/repoA/.git",
            isCurrentProject = true,
            projectExists = true,
            name = "release-old",
            isProtected = false,
            branchName = "main",
            headCommit = "1234567890abcdef",
            fullBuildCommit = "1234567890abcdef",
            appModuleName = "app",
            buildVariant = "debug",
            buildTarget = "APP",
            compileCommand = "./gradlew :app:assembleDebug",
            savedAt = 1_700_000_000_000L,
            lastUsedAt = 1_700_000_000_000L,
            indexedSizeBytes = 1024L,
            snapshotDir = badDir,
        )
        val goodSnap = badSnap.copy(
            id = "snap_20261224000005_eeeeeeee",
            projectKey = "repoB_5555",
            projectDir = "/work/repoB",
            isCurrentProject = false,
            snapshotDir = goodDir,
        )
        val dialogController = Mockito.mock(JuggControlPanelController::class.java)
        Mockito.`when`(dialogController.loadCacheSnapshotInventory()).thenReturn(
            com.sickworm.intellij.jugg.project.runtime.ManagedCacheSnapshotInventory(
                snapshotsRootDir = rootDir,
                snapshots = listOf(badSnap, goodSnap),
                pendingCleanupDirs = emptyList(),
                maxSnapshotsPerProject = 3,
                maxTotalSizeGiB = 10,
            ),
        )
        Mockito.`when`(dialogController.measureCacheSnapshotDirBytes(badDir)).thenThrow(RuntimeException("permission denied"))
        Mockito.`when`(dialogController.measureCacheSnapshotDirBytes(goodDir)).thenReturn(1024L * 1024L)

        lateinit var dialog: CacheSnapshotManagerDialog
        lateinit var dialogRoot: java.awt.Component
        SwingUtilities.invokeAndWait {
            dialog = CacheSnapshotManagerDialog(Mockito.mock(Project::class.java), dialogController)
            dialogRoot = topAncestor(dialog.preferredFocusedComponent)
        }
        try {
            waitForUiCondition("Size scan should complete even after a single directory error") {
                val summary = findLabelText(dialogRoot, "cacheSnapshots.summary")
                val badSize = findLabelText(dialogRoot, "cacheSnapshots.size.${badSnap.id}")
                val goodSize = findLabelText(dialogRoot, "cacheSnapshots.size.${goodSnap.id}")
                !summary.contains("Calculating") && summary.contains("1.0 MiB") &&
                    badSize == "Unavailable" && goodSize == "1.0 MiB"
            }
        } finally {
            SwingUtilities.invokeAndWait {
                com.intellij.openapi.util.Disposer.dispose(dialog.disposable)
            }
        }
    }

    private fun topAncestor(component: java.awt.Component): java.awt.Component {
        var current = component
        while (current.parent != null) current = current.parent
        return current
    }

    private fun findComponentByName(root: java.awt.Component, targetName: String): java.awt.Component? {
        if (root.name == targetName) return root
        if (root is java.awt.Container) {
            for (child in root.components) {
                findComponentByName(child, targetName)?.let { return it }
            }
        }
        return null
    }

    private fun findActionLinks(root: java.awt.Component): List<com.intellij.ui.components.ActionLink> {
        val result = mutableListOf<com.intellij.ui.components.ActionLink>()
        if (root is com.intellij.ui.components.ActionLink) result += root
        if (root is java.awt.Container) {
            for (child in root.components) result += findActionLinks(child)
        }
        return result
    }

    private fun findLabelText(root: java.awt.Component, targetName: String): String {
        return (findComponentByName(root, targetName) as? javax.swing.JLabel)?.text.orEmpty()
    }

    private fun findButtonByName(root: java.awt.Component, targetName: String): javax.swing.AbstractButton? {
        return findComponentByName(root, targetName) as? javax.swing.AbstractButton
    }

    private fun findButtons(root: java.awt.Component): List<javax.swing.AbstractButton> {
        val result = mutableListOf<javax.swing.AbstractButton>()
        if (root is javax.swing.AbstractButton) result += root
        if (root is java.awt.Container) {
            for (child in root.components) result += findButtons(child)
        }
        return result
    }

    private fun waitForUiCondition(message: String, timeoutMs: Long = 5_000L, predicate: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            var matched = false
            SwingUtilities.invokeAndWait { matched = predicate() }
            if (matched) return
            Thread.sleep(25)
        }
        var finalMatched = false
        SwingUtilities.invokeAndWait { finalMatched = predicate() }
        assertTrue(message, finalMatched)
    }

    private fun assertResponsiveRefresh(refresh: () -> Unit) {
        val uiReturned = CountDownLatch(1)
        SwingUtilities.invokeLater {
            refresh()
            controller.refreshSettings()
            controller.refreshSettings()
            uiReturned.countDown()
        }
        assertTrue(queryStarted.await(5, TimeUnit.SECONDS))
        assertTrue("The UI must not wait for devices", uiReturned.await(2, TimeUnit.SECONDS))
        assertTrue(controller.model.snapshot().settings.forceCompatDevices.isEmpty())

        releaseQuery.countDown()
        awaitDeviceRefresh()
        SwingUtilities.invokeAndWait {}

        val snapshot = controller.model.snapshot()
        assertEquals(listOf("Pixel 8"), snapshot.context.devices)
        assertEquals(listOf("Google Pixel 8"), snapshot.settings.forceCompatDevices.map { it.displayName })
        assertEquals("Repeated refreshes must share the pending device query", 1, queryCount.get())
    }

    private fun waitForDevices() {
        queryCount.incrementAndGet()
        queryStarted.countDown()
        assertTrue("Device query was not released", releaseQuery.await(10, TimeUnit.SECONDS))
    }

    private fun awaitDeviceRefresh() = runBlocking {
        withTimeout(5_000) { scopeJob.children.toList().joinAll() }
    }
}
