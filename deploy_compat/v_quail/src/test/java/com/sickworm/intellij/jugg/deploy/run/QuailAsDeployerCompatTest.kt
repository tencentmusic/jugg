package com.sickworm.intellij.jugg.deploy.run

import com.android.ddmlib.IDevice as StudioDevice
import com.android.sdklib.AndroidVersion as StudioAndroidVersion
import com.android.tools.deploy.proto.Deploy as StudioDeploy
import com.android.tools.deployer.ClassRedefiner
import com.android.tools.deployer.OptimisticApkSwapper
import com.android.tools.deployer.common.DeployerException
import com.android.tools.deployer.common.DeployerOption
import com.android.tools.deployer.common.Installer
import com.android.tools.deployer.common.OverlayId
import com.android.tools.deployer.model.Apk as StudioApk
import com.intellij.openapi.project.Project
import com.sickworm.intellij.jugg.deploy.api.Apk
import com.sickworm.intellij.jugg.deploy.api.ApkEntry
import com.sickworm.intellij.jugg.deploy.api.ByteString
import com.sickworm.intellij.jugg.deploy.api.Deploy
import com.sickworm.intellij.jugg.deploy.api.DexClass
import com.sickworm.intellij.jugg.deploy.api.DexComparator
import com.sickworm.intellij.jugg.deploy.api.FieldReInitState
import com.sickworm.intellij.jugg.deploy.api.IDevice
import com.sickworm.intellij.jugg.deploy.api.ILogger
import org.junit.Test
import org.mockito.Mockito
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import java.io.IOException
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

class QuailAsDeployerCompatTest {

    @Test
    fun `optimisticSwap pushOverlayOnly calls Installer overlayInstall directly for base and incremental overlays without OptimisticApkSwapper`() {
        val compat = QuailAsDeployerCompat()
        val converter = QuailDeployApiConverter()
        val device = converter.toJuggDevice(mock<StudioDevice>())
        val apk = quailApk(converter)
        val baseOverlayId = compat.createBaseOverlayId(listOf(apk))
        val incrementalOverlayId = compat.buildOverlayId(baseOverlayId, listOf(JuggOverlayFile("prev.dex", 9L)))

        val dexChanges = DexComparator.ChangedClasses(
            newClasses = listOf(DexClass("com/example/NewClass", 11L, byteArrayOf(1, 2), null)),
            modifiedClasses = listOf(DexClass("com/example/ModClass", 22L, byteArrayOf(3, 4), null)),
        )
        val fileEntry = ApkEntry("res/layout/main.xml", 33L, apk)
        val fileOverlays = mapOf(fileEntry to ByteString.copyFrom(byteArrayOf(5, 6)))

        // 1. Base install uses empty expectedOverlayId and bypasses OptimisticApkSwapper.
        val baseInstaller = mock<Installer>()
        var capturedBaseRequest: StudioDeploy.OverlayInstallRequest? = null
        whenever(baseInstaller.overlayInstall(any())).thenAnswer { invocation ->
            capturedBaseRequest = invocation.getArgument(0)
            StudioDeploy.OverlayInstallResponse.newBuilder()
                .setStatus(StudioDeploy.OverlayInstallResponse.Status.OK)
                .build()
        }
        val baseUpdate = compat.createOverlayUpdate(
            compat.createDeploymentCacheEntry(listOf(apk), baseOverlayId),
            dexChanges,
            fileOverlays,
        )
        val baseSession = sessionWith(compat, baseInstaller)
        Mockito.mockConstruction(OptimisticApkSwapper::class.java).use { swappers ->
            val resultId = compat.optimisticSwap(
                baseSession,
                emptyMap(),
                "com.example.app",
                true,
                listOf(1001),
                Deploy.Arch.ARCH_64_BIT,
                baseUpdate,
                device,
                mock<ILogger>(),
                true,
            )

            assertEquals(0, swappers.constructed().size)
            verify(baseInstaller, never()).verifyOverlayId(any(), any())
            val req = requireNotNull(capturedBaseRequest)
            assertEquals("com.example.app", req.packageName)
            assertEquals(StudioDeploy.Arch.ARCH_64_BIT, req.arch)
            assertEquals("", req.expectedOverlayId)
            assertEquals(resultId.sha, req.overlayId)
            assertFalse(resultId.isBaseInstall)
            assertEquals(
                listOf("com/example/NewClass.dex", "com/example/ModClass.dex", "base.apk/res/layout/main.xml"),
                req.overlayFilesList.map { it.path },
            )
            assertContentEquals(byteArrayOf(1, 2), req.overlayFilesList[0].content.toByteArray())
            assertContentEquals(byteArrayOf(3, 4), req.overlayFilesList[1].content.toByteArray())
            assertContentEquals(byteArrayOf(5, 6), req.overlayFilesList[2].content.toByteArray())
        }

        // 2. Incremental overlay passes previous overlay SHA as expectedOverlayId, including for open subclasses of QuailAsDeployerCompat.
        val subclassCompat = object : QuailAsDeployerCompat() {}
        val incInstaller = mock<Installer>()
        var capturedIncRequest: StudioDeploy.OverlayInstallRequest? = null
        whenever(incInstaller.overlayInstall(any())).thenAnswer { invocation ->
            capturedIncRequest = invocation.getArgument(0)
            StudioDeploy.OverlayInstallResponse.newBuilder()
                .setStatus(StudioDeploy.OverlayInstallResponse.Status.OK)
                .build()
        }
        val incUpdate = subclassCompat.createOverlayUpdate(
            subclassCompat.createDeploymentCacheEntry(listOf(apk), incrementalOverlayId),
            DexComparator.ChangedClasses(
                newClasses = listOf(DexClass("com/example/DeltaClass", 44L, byteArrayOf(7, 8), null)),
                modifiedClasses = emptyList(),
            ),
            emptyMap(),
        )
        Mockito.mockConstruction(OptimisticApkSwapper::class.java).use { swappers ->
            val resultId = subclassCompat.optimisticSwap(
                sessionWith(subclassCompat, incInstaller),
                emptyMap(),
                "com.example.app",
                false,
                emptyList(),
                Deploy.Arch.ARCH_32_BIT,
                incUpdate,
                device,
                mock<ILogger>(),
                true,
            )

            assertEquals(0, swappers.constructed().size)
            val req = requireNotNull(capturedIncRequest)
            assertEquals(incrementalOverlayId.sha, req.expectedOverlayId)
            assertEquals(resultId.sha, req.overlayId)
            assertEquals(StudioDeploy.Arch.ARCH_32_BIT, req.arch)
            assertEquals(listOf("com/example/DeltaClass.dex"), req.overlayFilesList.map { it.path })
            assertTrue(resultId.overlayFiles.any { it.path == "prev.dex" })
            assertTrue(resultId.overlayFiles.any { it.path == "com/example/DeltaClass.dex" })
        }
    }

    @Test
    fun `optimisticSwap pushOverlayOnly handles empty overlays for base and incremental updates`() {
        val compat = QuailAsDeployerCompat()
        val converter = QuailDeployApiConverter()
        val device = converter.toJuggDevice(mock<StudioDevice>())
        val apk = quailApk(converter)
        val baseOverlayId = compat.createBaseOverlayId(listOf(apk))
        val incOverlayId = compat.buildOverlayId(baseOverlayId, listOf(JuggOverlayFile("existing.dex", 5L)))
        val emptyDex = DexComparator.ChangedClasses(emptyList(), emptyList())

        val baseInstaller = mock<Installer>()
        var baseReq: StudioDeploy.OverlayInstallRequest? = null
        whenever(baseInstaller.overlayInstall(any())).thenAnswer { invocation ->
            baseReq = invocation.getArgument(0)
            StudioDeploy.OverlayInstallResponse.newBuilder()
                .setStatus(StudioDeploy.OverlayInstallResponse.Status.OK)
                .build()
        }
        val baseResult = compat.optimisticSwap(
            sessionWith(compat, baseInstaller),
            emptyMap(),
            "com.example.app",
            true,
            emptyList(),
            Deploy.Arch.ARCH_64_BIT,
            compat.createOverlayUpdate(compat.createDeploymentCacheEntry(listOf(apk), baseOverlayId), emptyDex, emptyMap()),
            device,
            mock<ILogger>(),
            true,
        )
        assertEquals("", requireNotNull(baseReq).expectedOverlayId)
        assertTrue(requireNotNull(baseReq).overlayFilesList.isEmpty())
        assertEquals(baseResult.sha, requireNotNull(baseReq).overlayId)

        val incInstaller = mock<Installer>()
        var incReq: StudioDeploy.OverlayInstallRequest? = null
        whenever(incInstaller.overlayInstall(any())).thenAnswer { invocation ->
            incReq = invocation.getArgument(0)
            StudioDeploy.OverlayInstallResponse.newBuilder()
                .setStatus(StudioDeploy.OverlayInstallResponse.Status.OK)
                .build()
        }
        val incResult = compat.optimisticSwap(
            sessionWith(compat, incInstaller),
            emptyMap(),
            "com.example.app",
            true,
            emptyList(),
            Deploy.Arch.ARCH_64_BIT,
            compat.createOverlayUpdate(compat.createDeploymentCacheEntry(listOf(apk), incOverlayId), emptyDex, emptyMap()),
            device,
            mock<ILogger>(),
            true,
        )
        assertEquals(incOverlayId.sha, requireNotNull(incReq).expectedOverlayId)
        assertTrue(requireNotNull(incReq).overlayFilesList.isEmpty())
        assertEquals(incResult.sha, requireNotNull(incReq).overlayId)
    }

    @Test
    fun `optimisticSwap pushOverlayOnly verifies overlay id when redefiner matches pid and maps installer errors`() {
        val compat = QuailAsDeployerCompat()
        val converter = QuailDeployApiConverter()
        val device = converter.toJuggDevice(mock<StudioDevice>())
        val apk = quailApk(converter)
        val overlayId = compat.buildOverlayId(compat.createBaseOverlayId(listOf(apk)), listOf(JuggOverlayFile("a.dex", 1L)))
        val update = compat.createOverlayUpdate(
            compat.createDeploymentCacheEntry(listOf(apk), overlayId),
            DexComparator.ChangedClasses(emptyList(), emptyList()),
            emptyMap(),
        )
        val matchingRedefiners = mapOf(42 to JuggClassRedefiner(mock<ClassRedefiner>()))
        val nonMatchingRedefiners = mapOf(99 to JuggClassRedefiner(mock<ClassRedefiner>()))

        // Non-matching pid skips verifyOverlayId and proceeds directly to overlayInstall.
        val skipVerifyInstaller = mock<Installer>()
        whenever(skipVerifyInstaller.overlayInstall(any())).thenReturn(
            StudioDeploy.OverlayInstallResponse.newBuilder()
                .setStatus(StudioDeploy.OverlayInstallResponse.Status.OK)
                .build(),
        )
        compat.optimisticSwap(
            sessionWith(compat, skipVerifyInstaller),
            nonMatchingRedefiners,
            "com.example.app",
            true,
            listOf(42),
            Deploy.Arch.ARCH_64_BIT,
            update,
            device,
            mock<ILogger>(),
            true,
        )
        verify(skipVerifyInstaller, never()).verifyOverlayId(any(), any())
        verify(skipVerifyInstaller).overlayInstall(any())

        // verifyOverlayId mismatch throws DeployerException (overlayIdMismatch) without invoking overlayInstall.
        val mismatchInstaller = mock<Installer>()
        whenever(mismatchInstaller.verifyOverlayId("com.example.app", overlayId.sha)).thenReturn(
            StudioDeploy.OverlayIdPushResponse.getDefaultInstance(),
        )
        val mismatchEx = assertFailsWith<DeployerException> {
            compat.optimisticSwap(
                sessionWith(compat, mismatchInstaller),
                matchingRedefiners,
                "com.example.app",
                true,
                listOf(42),
                Deploy.Arch.ARCH_64_BIT,
                update,
                device,
                mock<ILogger>(),
                true,
            )
        }
        assertEquals(compat.overlayIdMismatch().errorOrdinal, compat.wrapDeployerException(mismatchEx)?.errorOrdinal)
        verify(mismatchInstaller, never()).overlayInstall(any())

        // IOException in verifyOverlayId maps to DeployerException without invoking overlayInstall.
        val verifyIoInstaller = mock<Installer>()
        whenever(verifyIoInstaller.verifyOverlayId("com.example.app", overlayId.sha))
            .thenThrow(IOException("verify transport broken"))
        val verifyIoEx = assertFailsWith<DeployerException> {
            compat.optimisticSwap(
                sessionWith(compat, verifyIoInstaller),
                matchingRedefiners,
                "com.example.app",
                true,
                listOf(42),
                Deploy.Arch.ARCH_64_BIT,
                update,
                device,
                mock<ILogger>(),
                true,
            )
        }
        assertEquals(DeployerException.Error.INSTALLER_IO_EXCEPTION, verifyIoEx.error)
        val wrappedVerifyIo = assertNotNull(compat.wrapDeployerException(verifyIoEx))
        assertEquals(DeployerException.Error.INSTALLER_IO_EXCEPTION.ordinal, wrappedVerifyIo.errorOrdinal)
        assertSame(verifyIoEx, wrappedVerifyIo.cause)
        assertTrue(wrappedVerifyIo.details?.contains("verify transport broken") == true, "Unexpected details: ${wrappedVerifyIo.details}")
        verify(verifyIoInstaller, never()).overlayInstall(any())

        // Non-OK status from overlayInstall throws IllegalStateException carrying status name.
        for (badStatus in listOf(
            StudioDeploy.OverlayInstallResponse.Status.OVERLAY_ID_MISMATCH,
            StudioDeploy.OverlayInstallResponse.Status.OVERLAY_UPDATE_FAILED,
        )) {
            val badStatusInstaller = mock<Installer>()
            whenever(badStatusInstaller.verifyOverlayId("com.example.app", overlayId.sha)).thenReturn(
                StudioDeploy.OverlayIdPushResponse.newBuilder()
                    .setStatus(StudioDeploy.OverlayIdPushResponse.Status.OK)
                    .build(),
            )
            whenever(badStatusInstaller.overlayInstall(any())).thenReturn(
                StudioDeploy.OverlayInstallResponse.newBuilder()
                    .setStatus(badStatus)
                    .build(),
            )
            val statusEx = assertFailsWith<IllegalStateException> {
                compat.optimisticSwap(
                    sessionWith(compat, badStatusInstaller),
                    matchingRedefiners,
                    "com.example.app",
                    true,
                    listOf(42),
                    Deploy.Arch.ARCH_64_BIT,
                    update,
                    device,
                    mock<ILogger>(),
                    true,
                )
            }
            assertTrue(
                statusEx.message?.contains("OptimisticApkUpdater failed, status: ${badStatus.name}") == true,
                "Unexpected error message: ${statusEx.message}",
            )
        }

        // IOException from overlayInstall maps to DeployerException rather than being swallowed.
        val installIoInstaller = mock<Installer>()
        whenever(installIoInstaller.overlayInstall(any())).thenThrow(IOException("overlay write failed"))
        val installIoEx = assertFailsWith<DeployerException> {
            compat.optimisticSwap(
                sessionWith(compat, installIoInstaller),
                emptyMap(),
                "com.example.app",
                true,
                emptyList(),
                Deploy.Arch.ARCH_64_BIT,
                update,
                device,
                mock<ILogger>(),
                true,
            )
        }
        assertEquals(DeployerException.Error.INSTALLER_IO_EXCEPTION, installIoEx.error)
        val wrappedInstallIo = assertNotNull(compat.wrapDeployerException(installIoEx))
        assertEquals(DeployerException.Error.INSTALLER_IO_EXCEPTION.ordinal, wrappedInstallIo.errorOrdinal)
        assertSame(installIoEx, wrappedInstallIo.cause)
        assertTrue(wrappedInstallIo.details?.contains("overlay write failed") == true, "Unexpected details: ${wrappedInstallIo.details}")
    }

    @Test
    fun `optimisticSwap non-pushOverlayOnly enables structural redefinition and variable reinitialization and propagates failures`() {
        val converter = QuailDeployApiConverter()
        val device = converter.toJuggDevice(mock<StudioDevice>())
        val apk = quailApk(converter)
        val rawRedefiner = mock<ClassRedefiner>()

        // Verify both QuailAsDeployerCompat and an open subclass inheriting QuailAsDeployerCompat's shared contract.
        val implementations = listOf(
            QuailAsDeployerCompat(),
            object : QuailAsDeployerCompat() {},
        )
        for (compat in implementations) {
            val baseOverlayId = compat.createBaseOverlayId(listOf(apk))
            val update = compat.createOverlayUpdate(
                compat.createDeploymentCacheEntry(listOf(apk), baseOverlayId),
                DexComparator.ChangedClasses(emptyList(), emptyList()),
                emptyMap(),
            )
            var capturedOption: DeployerOption? = null
            var capturedRestart: Boolean? = null
            var capturedRedefiners: Map<*, *>? = null

            Mockito.mockConstruction(OptimisticApkSwapper::class.java) { swapper, context ->
                capturedRedefiners = context.arguments()[1] as Map<*, *>
                capturedRestart = context.arguments()[2] as Boolean
                capturedOption = context.arguments()[3] as DeployerOption
                val swapResult = OptimisticApkSwapper.SwapResult::class.java.declaredConstructors.single().apply {
                    isAccessible = true
                }.newInstance(baseOverlayId.raw as OverlayId, false) as OptimisticApkSwapper.SwapResult
                whenever(swapper.optimisticSwap(any(), any(), any(), any())).thenReturn(swapResult)
            }.use {
                val result = compat.optimisticSwap(
                    sessionWith(compat, mock<Installer>()),
                    mapOf(77 to JuggClassRedefiner(rawRedefiner)),
                    "com.example.app",
                    false,
                    listOf(77),
                    Deploy.Arch.ARCH_64_BIT,
                    update,
                    device,
                    mock<ILogger>(),
                    false,
                )
                assertEquals(baseOverlayId.sha, result.sha)
            }

            // Reversion of f626a2ee2 (default DeployerOption.Builder().build()) leaves both flags false and fails here.
            val option = requireNotNull(capturedOption)
            assertTrue(option.useStructuralRedefinition, "useStructuralRedefinition must be enabled")
            assertTrue(option.useVariableReinitialization, "useVariableReinitialization must be enabled")
            assertEquals(false, capturedRestart)
            assertSame(rawRedefiner, requireNotNull(capturedRedefiners)[77])
        }

        // Swapper DeployerException propagates rather than being swallowed.
        val compat = QuailAsDeployerCompat()
        val baseOverlayId = compat.createBaseOverlayId(listOf(apk))
        val update = compat.createOverlayUpdate(
            compat.createDeploymentCacheEntry(listOf(apk), baseOverlayId),
            DexComparator.ChangedClasses(emptyList(), emptyList()),
            emptyMap(),
        )
        Mockito.mockConstruction(OptimisticApkSwapper::class.java) { swapper, _ ->
            whenever(swapper.optimisticSwap(any(), any(), any(), any()))
                .thenThrow(DeployerException.overlayIdMismatch())
        }.use {
            val thrown = assertFailsWith<DeployerException> {
                compat.optimisticSwap(
                    sessionWith(compat, mock<Installer>()),
                    emptyMap(),
                    "com.example.app",
                    false,
                    listOf(77),
                    Deploy.Arch.ARCH_64_BIT,
                    update,
                    device,
                    mock<ILogger>(),
                    false,
                )
            }
            assertEquals(compat.overlayIdMismatch().errorOrdinal, compat.wrapDeployerException(thrown)?.errorOrdinal)
        }
    }

    @Test
    fun `invalid runtime state and boundary inputs fail fast with explicit errors`() {
        val compat = QuailAsDeployerCompat()
        val converter = QuailDeployApiConverter()
        val studioDevice = mock<StudioDevice>()
        val device = converter.toJuggDevice(studioDevice)
        val apk = quailApk(converter)
        val baseOverlayId = compat.createBaseOverlayId(listOf(apk))
        val validUpdate = compat.createOverlayUpdate(
            compat.createDeploymentCacheEntry(listOf(apk), baseOverlayId),
            DexComparator.ChangedClasses(emptyList(), emptyList()),
            emptyMap(),
        )

        // 1. Invalid rawInstaller fails fast with ClassCastException.
        assertFailsWith<ClassCastException> {
            compat.optimisticSwap(
                JuggInstallSession(compat, Any(), "v", { JuggInstallSession.PromptAction.CANCEL }, {}),
                emptyMap(),
                "com.example.app",
                true,
                emptyList(),
                Deploy.Arch.ARCH_64_BIT,
                validUpdate,
                device,
                mock<ILogger>(),
                true,
            )
        }

        // 2. Invalid OverlayId raw object in pushOverlayOnly fails fast without touching Installer.
        val installer = mock<Installer>()
        val invalidOverlayId = JuggOverlayId(Any(), "bad-sha", false, emptyList())
        val invalidOverlayUpdate = JuggOverlayUpdate(
            JuggDeploymentCacheEntry(Any(), listOf(apk), invalidOverlayId),
            DexComparator.ChangedClasses(emptyList(), emptyList()),
            emptyMap(),
            Any(),
        )
        assertFailsWith<ClassCastException> {
            compat.optimisticSwap(
                sessionWith(compat, installer),
                emptyMap(),
                "com.example.app",
                true,
                emptyList(),
                Deploy.Arch.ARCH_64_BIT,
                invalidOverlayUpdate,
                device,
                mock<ILogger>(),
                true,
            )
        }
        verify(installer, never()).overlayInstall(any())

        // 3. Invalid ClassRedefiner raw object in non-pushOverlayOnly fails fast without constructing swapper.
        Mockito.mockConstruction(OptimisticApkSwapper::class.java).use { swappers ->
            assertFailsWith<ClassCastException> {
                compat.optimisticSwap(
                    sessionWith(compat, installer),
                    mapOf(1 to JuggClassRedefiner(Any())),
                    "com.example.app",
                    false,
                    listOf(1),
                    Deploy.Arch.ARCH_64_BIT,
                    validUpdate,
                    device,
                    mock<ILogger>(),
                    false,
                )
            }
            assertEquals(0, swappers.constructed().size)
        }

        // 4. Foreign device / APK objects are rejected at the Quail converter boundary.
        assertFailsWith<IllegalArgumentException> {
            converter.toStudioDevice(mock<IDevice>())
        }
        assertFailsWith<IllegalArgumentException> {
            converter.toStudioApk(
                Apk("base.apk", "sum", "/tmp/base.apk", "com.example.app", emptyList(), emptyList(), emptyList(), emptyMap(), Any()),
            )
        }

        // 5. Converter preserves FieldReInitState and nullable dex entry.
        val fieldState = FieldReInitState(
            name = "counter",
            type = "I",
            staticVar = true,
            state = FieldReInitState.VariableState.CONSTANT,
            value = "42",
        )
        val convertedClasses = converter.toStudioChangedClasses(
            DexComparator.ChangedClasses(
                newClasses = listOf(DexClass("com/example/Demo", 123L, byteArrayOf(9), null, listOf(fieldState))),
                modifiedClasses = emptyList(),
            ),
        )
        val convertedClass = convertedClasses.newClasses.single()
        assertNull(convertedClass.dex)
        assertEquals(1, convertedClass.variableStates.size)
        assertEquals("counter", convertedClass.variableStates.single().name)
        assertEquals("42", convertedClass.variableStates.single().value)

        // 6. wrapDeployerException ignores unrelated Throwables and wraps DeployerException.
        assertNull(compat.wrapDeployerException(IllegalStateException("not deployer")))
        assertEquals(compat.remoteApkNotFound().errorOrdinal, compat.wrapDeployerException(DeployerException.remoteApkNotFound())?.errorOrdinal)
        assertEquals(compat.apiNotSupported().errorOrdinal, compat.wrapDeployerException(DeployerException.apiNotSupported())?.errorOrdinal)

        // 7. getIdeDeployStateResult handles missing device, missing package, unauthorized device, and low API level.
        val project = mock<Project>()
        assertEquals(IdeDeployState.deviceNotConnected, compat.getIdeDeployStateResult(project, null, "com.example.app"))
        assertEquals(IdeDeployState.canNotDetectApplicationId, compat.getIdeDeployStateResult(project, device, null))
        whenever(studioDevice.state).thenReturn(StudioDevice.DeviceState.UNAUTHORIZED)
        assertEquals(IdeDeployState.deviceNotAuthorized, compat.getIdeDeployStateResult(project, device, "com.example.app"))
        whenever(studioDevice.state).thenReturn(StudioDevice.DeviceState.ONLINE)
        whenever(studioDevice.version).thenReturn(StudioAndroidVersion(IAsDeployerCompat.MIN_DEVICE_API - 1))
        assertEquals(IdeDeployState.incompatibleDeviceApiLevel, compat.getIdeDeployStateResult(project, device, "com.example.app"))
    }

    private fun sessionWith(compat: QuailAsDeployerCompat, installer: Installer): JuggInstallSession {
        return JuggInstallSession(compat, installer, "test-version", { JuggInstallSession.PromptAction.CANCEL }, {})
    }

    private fun quailApk(converter: QuailDeployApiConverter): Apk {
        val studioApk = StudioApk.builder()
            .setName("base.apk")
            .setChecksum("apk-sum")
            .setPath("/tmp/base.apk")
            .setPackageName("com.example.app")
            .build()
        return converter.toJuggApk(studioApk)
    }
}
