package com.sickworm.intellij.jugg.deploy.run

import com.android.ddmlib.IDevice
import com.android.tools.deploy.proto.Deploy
import com.android.tools.deployer.DexComparator as StudioDexComparator
import com.android.tools.deployer.OptimisticApkSwapper
import com.android.tools.deployer.model.DexClass as StudioDexClass
import com.android.tools.deployer.Version
import com.android.tools.deployer.common.AdbClient
import com.android.tools.deployer.common.DeployerException
import com.android.tools.deployer.common.DeployerOption
import com.android.tools.deployer.common.InstallStatus
import com.android.tools.deployer.common.Installer
import com.android.tools.deployer.common.OverlayId
import com.google.common.collect.ImmutableList
import com.sickworm.intellij.jugg.deploy.api.Apk
import com.sickworm.intellij.jugg.deploy.api.ApkEntry
import com.sickworm.intellij.jugg.deploy.api.ByteString
import com.sickworm.intellij.jugg.deploy.api.Deploy as JuggDeploy
import com.sickworm.intellij.jugg.deploy.api.DexClass
import com.sickworm.intellij.jugg.deploy.api.DexComparator
import com.sickworm.intellij.jugg.deploy.api.ILogger
import java.io.IOException
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import org.mockito.kotlin.any
import org.mockito.Mockito
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class StandaloneApplyChangesExecutorTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun `standalone installation passes downgrade flag to adb without uninstalling the existing app`() {
        val device = mock<IDevice>()
        whenever(device.version).thenReturn(com.android.sdklib.AndroidVersion(30))
        whenever(device.abis).thenReturn(listOf("arm64-v8a"))
        val converter = StandaloneDeployApiConverter()
        val executor = StandaloneApplyChangesExecutor()

        for (allowed in listOf(false, true)) {
            val session = JuggInstallSession(executor, mock<Installer>(), "test", {
                JuggInstallSession.PromptAction.CANCEL
            }, {}).apply { allowDowngrade = allowed }
            Mockito.mockConstruction(AdbClient::class.java) { adb, _ ->
                whenever(adb.install(any(), any(), any())).thenAnswer { invocation ->
                    val flags = invocation.getArgument<List<String>>(1)
                    val status = if ("-d" in flags) InstallStatus.OK else InstallStatus.INSTALL_FAILED_VERSION_DOWNGRADE
                    AdbClient.InstallResult(status, "version downgrade")
                }
            }.use { adbs ->
                if (allowed) {
                    assertTrue(executor.install(converter.toJuggDevice(device), session, mock<ILogger>(),
                        "com.example.app", emptyList(), JuggInstallSession.Mode.FULL))
                } else {
                    assertFailsWith<DeployerException> {
                        executor.install(converter.toJuggDevice(device), session, mock<ILogger>(),
                            "com.example.app", emptyList(), JuggInstallSession.Mode.FULL)
                    }
                }
                Mockito.verify(adbs.constructed().single(), Mockito.never()).uninstall(any())
            }
        }
    }

    @Test
    fun `standalone rejected downgrade does not use automatic uninstall confirmation`() {
        val device = mock<IDevice>()
        whenever(device.version).thenReturn(com.android.sdklib.AndroidVersion(30))
        whenever(device.abis).thenReturn(listOf("arm64-v8a"))
        val executor = StandaloneApplyChangesExecutor()
        val session = JuggInstallSession(executor, mock<Installer>(), "test", {
            JuggInstallSession.PromptAction.UNINSTALL
        }, {}).apply { allowDowngrade = true }

        Mockito.mockConstruction(AdbClient::class.java) { adb, _ ->
            whenever(adb.install(any(), any(), any())).thenReturn(
                AdbClient.InstallResult(InstallStatus.INSTALL_FAILED_VERSION_DOWNGRADE, "device rejected -d"),
            )
        }.use { adbs ->
            assertFailsWith<DeployerException> {
                executor.install(StandaloneDeployApiConverter().toJuggDevice(device), session, mock<ILogger>(),
                    "com.example.app", emptyList(), JuggInstallSession.Mode.FULL)
            }
            Mockito.verify(adbs.constructed().single(), Mockito.never()).uninstall(any())
        }
    }

    @Test
    fun `create install session uses matching Quail protocol version`() {
        val executor = StandaloneApplyChangesExecutor()
        val converter = StandaloneDeployApiConverter()
        val session = executor.createInstallSession(
            temporaryFolder.newFolder("installer").path,
            converter.toJuggDevice(mock<IDevice>()),
            mock<ILogger>(),
            { JuggInstallSession.PromptAction.UNINSTALL },
            {},
        )

        assertEquals(Version.hash(), session.installerVersion)
        assertTrue(session.rawInstaller.javaClass.name == "com.android.tools.deployer.AdbInstaller")
    }

    @Test
    fun `standalone changed class conversion keeps nullable dex`() {
        val changedClasses = DexComparator.ChangedClasses(
            newClasses = listOf(DexClass("new.Class", 1L, byteArrayOf(1), null)),
            modifiedClasses = listOf(DexClass("modified.Class", 2L, byteArrayOf(2), null)),
        )

        val converted = StandaloneDeployApiConverter().toStudioChangedClasses(changedClasses)

        assertNull(converted.newClasses.single().dex)
        assertNull(converted.modifiedClasses.single().dex)
    }

    @Test
    fun `standalone device conversion preserves identity and stable fields`() {
        val device = mock<IDevice>()
        whenever(device.serialNumber).thenReturn("serial-1")
        whenever(device.name).thenReturn("Pixel")

        val converter = StandaloneDeployApiConverter()
        val first = converter.toJuggDevice(device)
        val second = converter.toJuggDevice(device)

        assertSame(first, second)
        assertEquals(first, second)
        assertEquals(first.hashCode(), second.hashCode())
        assertEquals("serial-1", first.serialNumber)
        assertEquals("Pixel", first.name)
    }

    @Test
    fun `standalone changed class conversion preserves field reinitialization states`() {
        val state = Deploy.ClassDef.FieldReInitState.newBuilder()
            .setName("value")
            .setType("I")
            .setStaticVar(true)
            .setState(Deploy.ClassDef.FieldReInitState.VariableState.CONSTANT)
            .setValue("7")
            .build()
        val rawClass = StudioDexClass("demo.Class", 1L, byteArrayOf(1), null, ImmutableList.of(state))
        val converter = StandaloneDeployApiConverter()

        val owned = converter.toJuggChangedClasses(StudioDexComparator.ChangedClasses(listOf(rawClass), emptyList()))
        val restored = converter.toStudioChangedClasses(owned)

        assertEquals(listOf(state), restored.newClasses.single().variableStates)
    }

    @Test
    fun `optimisticSwap pushOverlayOnly calls Installer overlayInstall directly for base and incremental overlays`() {
        val executor = StandaloneApplyChangesExecutor()
        val converter = StandaloneDeployApiConverter()
        val device = converter.toJuggDevice(mock<IDevice>())
        val apk = standaloneApk(converter)
        val baseOverlayId = executor.createBaseOverlayId(listOf(apk))
        val incrementalOverlayId = executor.buildOverlayId(baseOverlayId, listOf(JuggOverlayFile("prev.dex", 9L)))

        val dexChanges = DexComparator.ChangedClasses(
            newClasses = listOf(DexClass("com/example/NewClass", 11L, byteArrayOf(1, 2), null)),
            modifiedClasses = listOf(DexClass("com/example/ModClass", 22L, byteArrayOf(3, 4), null)),
        )
        val fileEntry = ApkEntry("res/layout/main.xml", 33L, apk)
        val fileOverlays = mapOf(fileEntry to ByteString.copyFrom(byteArrayOf(5, 6)))

        // 1. Base install sets expectedOverlayId = "" and skips OptimisticApkSwapper.
        val installerBase = mock<Installer>()
        var capturedBaseReq: Deploy.OverlayInstallRequest? = null
        whenever(installerBase.overlayInstall(any())).thenAnswer {
            capturedBaseReq = it.getArgument(0)
            Deploy.OverlayInstallResponse.newBuilder().setStatus(Deploy.OverlayInstallResponse.Status.OK).build()
        }
        val baseUpdate = executor.createOverlayUpdate(
            executor.createDeploymentCacheEntry(listOf(apk), baseOverlayId),
            dexChanges,
            fileOverlays,
        )
        val baseSession = JuggInstallSession(executor, installerBase, "v", { JuggInstallSession.PromptAction.CANCEL }, {})
        Mockito.mockConstruction(OptimisticApkSwapper::class.java).use { swappers ->
            val resultId = executor.optimisticSwap(
                baseSession, emptyMap(), "com.example.app", true, emptyList(),
                JuggDeploy.Arch.ARCH_64_BIT, baseUpdate, device, mock<ILogger>(), true,
            )
            assertEquals(0, swappers.constructed().size)
            val req = requireNotNull(capturedBaseReq)
            assertEquals("", req.expectedOverlayId)
            assertEquals(resultId.sha, req.overlayId)
            assertEquals(
                listOf("com/example/NewClass.dex", "com/example/ModClass.dex", "base.apk/res/layout/main.xml"),
                req.overlayFilesList.map { it.path },
            )
        }

        // 2. Incremental overlay sets expectedOverlayId = previous sha.
        val installerInc = mock<Installer>()
        var capturedIncReq: Deploy.OverlayInstallRequest? = null
        whenever(installerInc.overlayInstall(any())).thenAnswer {
            capturedIncReq = it.getArgument(0)
            Deploy.OverlayInstallResponse.newBuilder().setStatus(Deploy.OverlayInstallResponse.Status.OK).build()
        }
        val incUpdate = executor.createOverlayUpdate(
            executor.createDeploymentCacheEntry(listOf(apk), incrementalOverlayId),
            DexComparator.ChangedClasses(emptyList(), emptyList()),
            emptyMap(),
        )
        val incSession = JuggInstallSession(executor, installerInc, "v", { JuggInstallSession.PromptAction.CANCEL }, {})
        executor.optimisticSwap(
            incSession, emptyMap(), "com.example.app", true, emptyList(),
            JuggDeploy.Arch.ARCH_64_BIT, incUpdate, device, mock<ILogger>(), true,
        )
        assertEquals(incrementalOverlayId.sha, capturedIncReq?.expectedOverlayId)
    }

    @Test
    fun `pushOverlayOnly verifies overlay id when debugger matches pid and maps installer errors`() {
        val executor = StandaloneApplyChangesExecutor()
        val converter = StandaloneDeployApiConverter()
        val device = converter.toJuggDevice(mock<IDevice>())
        val apk = standaloneApk(converter)
        val overlayId = executor.buildOverlayId(executor.createBaseOverlayId(listOf(apk)), listOf(JuggOverlayFile("a.dex", 1L)))
        val update = executor.createOverlayUpdate(
            executor.createDeploymentCacheEntry(listOf(apk), overlayId),
            DexComparator.ChangedClasses(emptyList(), emptyList()),
            emptyMap(),
        )
        val redefiners = mapOf(42 to JuggClassRedefiner(Any()))

        // Mismatch from verifyOverlayId throws DeployerException without calling overlayInstall.
        val mismatchInstaller = mock<Installer>()
        whenever(mismatchInstaller.verifyOverlayId("com.example.app", overlayId.sha)).thenReturn(
            Deploy.OverlayIdPushResponse.getDefaultInstance(),
        )
        val mismatchSession = JuggInstallSession(executor, mismatchInstaller, "v", { JuggInstallSession.PromptAction.CANCEL }, {})
        assertFailsWith<DeployerException> {
            executor.optimisticSwap(
                mismatchSession, redefiners, "com.example.app", true, listOf(42),
                JuggDeploy.Arch.ARCH_64_BIT, update, device, mock<ILogger>(), true,
            )
        }
        Mockito.verify(mismatchInstaller, Mockito.never()).overlayInstall(any())

        // IOException in verifyOverlayId wraps as DeployerException.
        val verifyIoInstaller = mock<Installer>()
        whenever(verifyIoInstaller.verifyOverlayId(any(), any())).thenThrow(IOException("verify io"))
        assertFailsWith<DeployerException> {
            executor.optimisticSwap(
                JuggInstallSession(executor, verifyIoInstaller, "v", { JuggInstallSession.PromptAction.CANCEL }, {}),
                redefiners, "com.example.app", true, listOf(42),
                JuggDeploy.Arch.ARCH_64_BIT, update, device, mock<ILogger>(), true,
            )
        }

        // Non-OK overlayInstall throws IllegalStateException with status.
        val badStatusInstaller = mock<Installer>()
        whenever(badStatusInstaller.verifyOverlayId("com.example.app", overlayId.sha)).thenReturn(
            Deploy.OverlayIdPushResponse.newBuilder().setStatus(Deploy.OverlayIdPushResponse.Status.OK).build(),
        )
        whenever(badStatusInstaller.overlayInstall(any())).thenReturn(
            Deploy.OverlayInstallResponse.newBuilder().setStatus(Deploy.OverlayInstallResponse.Status.OVERLAY_ID_MISMATCH).build(),
        )
        val statusEx = assertFailsWith<IllegalStateException> {
            executor.optimisticSwap(
                JuggInstallSession(executor, badStatusInstaller, "v", { JuggInstallSession.PromptAction.CANCEL }, {}),
                redefiners, "com.example.app", true, listOf(42),
                JuggDeploy.Arch.ARCH_64_BIT, update, device, mock<ILogger>(), true,
            )
        }
        assertTrue(statusEx.message!!.contains("OptimisticApkUpdater failed, status: OVERLAY_ID_MISMATCH"))

        // IOException in overlayInstall wraps as DeployerException.
        val installIoInstaller = mock<Installer>()
        whenever(installIoInstaller.overlayInstall(any())).thenThrow(IOException("install io"))
        assertFailsWith<DeployerException> {
            executor.optimisticSwap(
                JuggInstallSession(executor, installIoInstaller, "v", { JuggInstallSession.PromptAction.CANCEL }, {}),
                emptyMap(), "com.example.app", true, emptyList(),
                JuggDeploy.Arch.ARCH_64_BIT, update, device, mock<ILogger>(), true,
            )
        }
    }

    @Test
    fun `optimisticSwap non-pushOverlayOnly enables structural redefinition and variable reinitialization`() {
        val executor = StandaloneApplyChangesExecutor()
        val converter = StandaloneDeployApiConverter()
        val device = converter.toJuggDevice(mock<IDevice>())
        val apk = standaloneApk(converter)
        val baseOverlayId = executor.createBaseOverlayId(listOf(apk))
        val update = executor.createOverlayUpdate(
            executor.createDeploymentCacheEntry(listOf(apk), baseOverlayId),
            DexComparator.ChangedClasses(emptyList(), emptyList()),
            emptyMap(),
        )
        var capturedOption: DeployerOption? = null

        Mockito.mockConstruction(OptimisticApkSwapper::class.java) { swapper, context ->
            capturedOption = context.arguments()[3] as DeployerOption
            val swapResult = OptimisticApkSwapper.SwapResult::class.java.declaredConstructors.single().apply {
                isAccessible = true
            }.newInstance(baseOverlayId.raw as OverlayId, false) as OptimisticApkSwapper.SwapResult
            whenever(swapper.optimisticSwap(any(), any(), any(), any())).thenReturn(swapResult)
        }.use {
            val result = executor.optimisticSwap(
                JuggInstallSession(executor, mock<Installer>(), "v", { JuggInstallSession.PromptAction.CANCEL }, {}),
                emptyMap(), "com.example.app", false, listOf(100),
                JuggDeploy.Arch.ARCH_64_BIT, update, device, mock<ILogger>(), false,
            )
            assertEquals(baseOverlayId.sha, result.sha)
        }

        val option = requireNotNull(capturedOption)
        assertTrue(option.useStructuralRedefinition)
        assertTrue(option.useVariableReinitialization)
    }

    private fun standaloneApk(converter: StandaloneDeployApiConverter): Apk {
        val studioApk = com.android.tools.deployer.model.Apk.builder()
            .setName("base.apk")
            .setChecksum("apk-sum")
            .setPath("/tmp/base.apk")
            .setPackageName("com.example.app")
            .build()
        return converter.toJuggApk(studioApk)
    }
}
