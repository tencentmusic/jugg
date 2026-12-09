package com.sickworm.intellij.jugg.deploy.run.applychanges

import com.intellij.openapi.diagnostic.Logger
import com.sickworm.intellij.jugg.compiler.CompileUiHandler
import com.sickworm.intellij.jugg.deploy.AppSandboxExecutor
import com.sickworm.intellij.jugg.deploy.IDeviceAdb
import com.sickworm.intellij.jugg.deploy.api.AndroidVersion
import com.sickworm.intellij.jugg.deploy.api.Apk
import com.sickworm.intellij.jugg.deploy.api.ApkEntry
import com.sickworm.intellij.jugg.deploy.api.ByteString
import com.sickworm.intellij.jugg.deploy.api.Deploy
import com.sickworm.intellij.jugg.deploy.api.DexComparator
import com.sickworm.intellij.jugg.deploy.api.IDevice
import com.sickworm.intellij.jugg.deploy.api.ILogger
import com.sickworm.intellij.jugg.deploy.hotreload.DirectAppSandboxDeployResult
import com.sickworm.intellij.jugg.deploy.hotreload.DirectAppSandboxDeployTransport
import com.sickworm.intellij.jugg.deploy.hotreload.RootlessCompatPending
import com.sickworm.intellij.jugg.deploy.nativesandbox.NativeLibraryDelta
import com.sickworm.intellij.jugg.deploy.nativesandbox.NativeSandboxWriter
import com.sickworm.intellij.jugg.deploy.run.DeployItem
import com.sickworm.intellij.jugg.deploy.run.IApplyChangesExecutor
import com.sickworm.intellij.jugg.deploy.run.IJuggDeployerDeploymentService
import com.sickworm.intellij.jugg.deploy.run.JuggClassRedefiner
import com.sickworm.intellij.jugg.deploy.run.JuggDeployData
import com.sickworm.intellij.jugg.deploy.run.JuggDeployerException
import com.sickworm.intellij.jugg.deploy.run.JuggDeploymentCacheEntry
import com.sickworm.intellij.jugg.deploy.run.JuggInstallSession
import com.sickworm.intellij.jugg.deploy.run.JuggInstallSession.PromptAction
import com.sickworm.intellij.jugg.deploy.run.JuggOverlayFile
import com.sickworm.intellij.jugg.deploy.run.JuggOverlayId
import com.sickworm.intellij.jugg.deploy.run.JuggOverlayUpdate
import com.sickworm.intellij.jugg.deploy.run.LaunchContext
import com.sickworm.intellij.jugg.deploy.run.NoDeployDebugger
import com.sickworm.intellij.jugg.deploy.run.utils.AdbLogWrapper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mockito.Mockito
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import java.io.File
import java.io.RandomAccessFile
import kotlin.test.assertFailsWith

class JuggDeployerNativeOverlayTest {

    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun `storeEntryWithNativeOverlays stages, publishes, stores cache entry, and discards in order`() {
        val largeSo = createFileBackedNativeLib()
        val events = mutableListOf<String>()
        val fixture = createFixture(
            sandboxAvailable = true,
            onStoreEntry = { events += "storeEntry" },
        )

        val result = Mockito.mockConstruction(NativeSandboxWriter::class.java) { writer, _ ->
            doAnswer { events += "stage"; null }.whenever(writer).stage(any())
            doAnswer { events += "publish"; null }.whenever(writer).publish(any())
            doAnswer { events += "rollback"; null }.whenever(writer).rollback(any())
            doAnswer { events += "discard"; null }.whenever(writer).discard(any())
        }.use {
            fixture.deployer.fullSwap(
                listOf(fixture.apk.path),
                JuggDeployData.forDryDeploy(emptyList()).copy(nativeLibraryOverlays = listOf(largeSo)),
            )
        }

        assertEquals("next-overlay", result.overlayId)
        assertEquals(listOf("stage", "publish", "storeEntry", "discard"), events)
    }

    @Test
    fun `publish or storeEntry failure rolls back, discards, and propagates original exception`() {
        val largeSo = createFileBackedNativeLib()
        val publishFailure = IllegalStateException("publish boom")
        val publishEvents = mutableListOf<String>()
        val fixture1 = createFixture(sandboxAvailable = true)

        val thrown1 = Mockito.mockConstruction(NativeSandboxWriter::class.java) { writer, _ ->
            doAnswer { publishEvents += "stage"; null }.whenever(writer).stage(any())
            doAnswer {
                publishEvents += "publish"
                throw publishFailure
            }.whenever(writer).publish(any())
            doAnswer { publishEvents += "rollback"; null }.whenever(writer).rollback(any())
            doAnswer { publishEvents += "discard"; null }.whenever(writer).discard(any())
        }.use {
            assertFailsWith<IllegalStateException> {
                fixture1.deployer.fullSwap(
                    listOf(fixture1.apk.path),
                    JuggDeployData.forDryDeploy(emptyList()).copy(nativeLibraryOverlays = listOf(largeSo)),
                )
            }
        }
        assertSame(publishFailure, thrown1)
        assertEquals(listOf("stage", "publish", "rollback", "discard"), publishEvents)

        val storeFailure = IllegalStateException("store boom")
        val rollbackFailure = RuntimeException("rollback boom")
        val storeEvents = mutableListOf<String>()
        val fixture2 = createFixture(
            sandboxAvailable = true,
            onStoreEntry = {
                storeEvents += "storeEntry"
                throw storeFailure
            },
        )
        val thrown2 = Mockito.mockConstruction(NativeSandboxWriter::class.java) { writer, _ ->
            doAnswer { storeEvents += "stage"; null }.whenever(writer).stage(any())
            doAnswer { storeEvents += "publish"; null }.whenever(writer).publish(any())
            doAnswer {
                storeEvents += "rollback"
                throw rollbackFailure
            }.whenever(writer).rollback(any())
            doAnswer { storeEvents += "discard"; null }.whenever(writer).discard(any())
        }.use {
            assertFailsWith<IllegalStateException> {
                fixture2.deployer.fullSwap(
                    listOf(fixture2.apk.path),
                    JuggDeployData.forDryDeploy(emptyList()).copy(nativeLibraryOverlays = listOf(largeSo)),
                )
            }
        }
        assertSame(storeFailure, thrown2)
        assertEquals(listOf(rollbackFailure), thrown2.suppressed.toList())
        assertEquals(listOf("stage", "publish", "storeEntry", "rollback", "discard"), storeEvents)
    }

    @Test
    fun `unavailable sandbox and rootless pending request reject file-backed native overlays`() {
        val largeSo = createFileBackedNativeLib()

        val unavailableFixture = createFixture(sandboxAvailable = false)
        val sandboxError = Mockito.mockConstruction(DirectAppSandboxDeployTransport::class.java) { transport, _ ->
            whenever(transport.tryDeploy(any(), any(), anyOrNull(), any(), any(), any())).thenReturn(null)
        }.use {
            assertFailsWith<IllegalStateException> {
                unavailableFixture.deployer.fullSwap(
                    listOf(unavailableFixture.apk.path),
                    JuggDeployData.forDryDeploy(emptyList()).copy(nativeLibraryOverlays = listOf(largeSo)),
                )
            }
        }
        assertTrue(sandboxError.message!!.contains("requires app sandbox access"))

        val rootlessFixture = createFixture(sandboxAvailable = true)
        val rootlessError = Mockito.mockConstruction(DirectAppSandboxDeployTransport::class.java) { transport, _ ->
            whenever(transport.tryDeploy(any(), any(), anyOrNull(), any(), any(), any())).thenReturn(
                DirectAppSandboxDeployResult(
                    overlayId = JuggOverlayId(Any(), "rootless-overlay", isBaseInstall = false),
                    needsRestart = true,
                    pendingRequest = RootlessCompatPending(
                        packageName = PACKAGE_NAME,
                        requestId = "req-1",
                        overlayId = JuggOverlayId(Any(), "rootless-overlay", isBaseInstall = false),
                        apkPaths = listOf(rootlessFixture.apk.path),
                    ),
                ),
            )
        }.use {
            assertFailsWith<IllegalStateException> {
                rootlessFixture.deployer.fullSwap(
                    listOf(rootlessFixture.apk.path),
                    JuggDeployData.forDryDeploy(emptyList()).copy(nativeLibraryOverlays = listOf(largeSo)),
                )
            }
        }
        assertTrue(rootlessError.message!!.contains("Large native library overlay cannot be deferred"))
    }

    @Test
    fun `missing deployment cache entry rejects file-backed native overlays with remoteApkNotFound`() {
        val largeSo = createFileBackedNativeLib()
        val fixture = createFixture(sandboxAvailable = true, loadCacheEntry = false)

        val error = assertFailsWith<JuggDeployerException> {
            fixture.deployer.fullSwap(
                listOf(fixture.apk.path),
                JuggDeployData.forDryDeploy(emptyList()).copy(nativeLibraryOverlays = listOf(largeSo)),
            )
        }
        assertEquals("remote apk not found", error.message)
    }

    private fun createFileBackedNativeLib(): DeployItem {
        val soFile = File(folder.root, "libhuge.so")
        RandomAccessFile(soFile, "rw").use { raf ->
            raf.setLength(256L * 1024 * 1024)
        }
        return DeployItem.fileBackedNativeLib(
            name = "lib/arm64-v8a/libhuge.so",
            checksum = 123L,
            file = soFile,
            apkPath = "/tmp/base.apk",
        )
    }

    private fun createFixture(
        sandboxAvailable: Boolean,
        loadCacheEntry: Boolean = true,
        onStoreEntry: () -> Unit = {},
    ): Fixture {
        val apk = Apk("base.apk", "sum", "/tmp/base.apk", PACKAGE_NAME, emptyList(), emptyList(), emptyList(), emptyMap())
        val baseOverlayId = JuggOverlayId(Any(), "base-overlay", isBaseInstall = false)
        val nextOverlayId = JuggOverlayId(Any(), "next-overlay", isBaseInstall = false)
        val cacheEntry = JuggDeploymentCacheEntry(Any(), listOf(apk), baseOverlayId)

        val device = mock<IDevice>()
        whenever(device.version).thenReturn(AndroidVersion(34))
        whenever(device.serialNumber).thenReturn("emulator-5554")

        val adb = FakeNativeAdb(sandboxAvailable)
        val executor = FakeSwapExecutor(apk, nextOverlayId, cacheEntry)
        val deploymentService = mock<IJuggDeployerDeploymentService>()
        whenever(deploymentService.loadEntry(any(), any(), any(), any())).thenReturn(if (loadCacheEntry) cacheEntry else null)
        doAnswer { onStoreEntry(); null }.whenever(deploymentService).storeEntry(any(), any(), any(), any(), any(), any())
        val logger = AdbLogWrapper(mock<Logger>())
        val launchContext = LaunchContext(
            device = device,
            deviceAdb = adb,
            installersRoot = "/tmp/installers",
            installSession = JuggInstallSession(executor, Any(), "inst", { PromptAction.UNINSTALL }, {}),
            deployDebugger = NoDeployDebugger,
            deviceAbi = "arm64-v8a",
            exceptOverlayIds = emptyMap(),
            isSkipExceptOverlayCheck = true,
            compileUiHandler = CompileUiHandler.DEFAULT,
            isDirectOverlaySettingsEnabled = false,
            isDeviceReadyDeploy = true,
            isAllowDirectOverlayDeploy = false,
        )
        val deployer = JuggDeployer(
            nativeLibraryDelta = mock<NativeLibraryDelta>(),
            launchContext = launchContext,
            deploymentService = deploymentService,
            logger = logger,
            applyChangesExecutor = executor,
        )
        return Fixture(apk, deployer)
    }

    private data class Fixture(
        val apk: Apk,
        val deployer: JuggDeployer,
    )

    private class FakeNativeAdb(
        private val sandboxAvailable: Boolean,
    ) : IDeviceAdb {
        override val displayName: String = "fake"
        override val api: Int = 34
        override val serial: String = "emulator-5554"
        override val isOnline: Boolean = true

        override fun execAdbShellCmd(cmd: String): String {
            return when {
                cmd.startsWith("dumpsys package ") -> "dataDir=/data/user/0/$PACKAGE_NAME"
                cmd.startsWith("id -u") -> "2000"
                cmd.startsWith("id -Z") -> "u:r:shell:s0"
                else -> ""
            }
        }

        override fun execAdbShellScript(cmd: String): String {
            if (!sandboxAvailable) return ""
            return if (cmd.contains("__JUGG_RUN_AS_OK__")) {
                "__JUGG_RUN_AS_OK__:10001\n__JUGG_RUN_AS_CONTEXT__:ctx|ctx"
            } else {
                ""
            }
        }

        override fun push(from: File, to: String): Boolean = true
        override fun pull(from: String, to: File): Boolean = true
        override fun getDefaultLaunchActivity(apkFile: File): String? = null
        override fun getArch(packageName: String): String = "ARCH_64_BIT"
        override fun getProperty(name: String): String? = null
    }

    private class FakeSwapExecutor(
        private val apk: Apk,
        private val nextOverlayId: JuggOverlayId,
        private val cacheEntry: JuggDeploymentCacheEntry,
    ) : IApplyChangesExecutor {
        override fun parseApks(paths: List<String>): List<Apk> = listOf(apk)
        override fun getPackageName(apks: List<Apk>): String = PACKAGE_NAME
        override fun createBaseOverlayId(apks: List<Apk>): JuggOverlayId = cacheEntry.overlayId
        override fun buildOverlayId(base: JuggOverlayId, addedFiles: List<JuggOverlayFile>): JuggOverlayId = nextOverlayId
        override fun createOverlayUpdate(
            cachedDump: JuggDeploymentCacheEntry,
            dexOverlays: DexComparator.ChangedClasses,
            fileOverlays: Map<ApkEntry, ByteString>,
        ): JuggOverlayUpdate = JuggOverlayUpdate(cachedDump, dexOverlays, fileOverlays, Any())
        override fun dumpApks(session: JuggInstallSession, apks: List<Apk>): List<Apk> = listOf(apk)
        override fun remoteApkNotFound(): JuggDeployerException = JuggDeployerException(1, "remote apk not found", null)
        override fun overlayIdMismatch(): JuggDeployerException = JuggDeployerException(2, "overlay id mismatch", null)
        override fun apiNotSupported(): JuggDeployerException = JuggDeployerException(3, "api not supported", null)
        override fun wrapDeployerException(e: Throwable): JuggDeployerException? = null
        override fun createDeploymentCacheEntry(apks: List<Apk>, overlayId: JuggOverlayId): JuggDeploymentCacheEntry =
            JuggDeploymentCacheEntry(Any(), apks, overlayId)
        override fun createInstallSession(
            installersFolder: String,
            device: IDevice,
            logger: ILogger,
            onPrompt: (String) -> PromptAction,
            onMessage: (String) -> Unit,
        ): JuggInstallSession = JuggInstallSession(this, Any(), installersFolder, onPrompt, onMessage)
        override fun install(
            device: IDevice,
            session: JuggInstallSession,
            logger: ILogger,
            packageName: String,
            apks: List<String>,
            installMode: JuggInstallSession.Mode,
        ): Boolean = true
        override fun getInstallMode(): JuggInstallSession.Mode = JuggInstallSession.Mode.DELTA
        override fun optimisticSwap(
            session: JuggInstallSession,
            redefiners: Map<Int, JuggClassRedefiner>,
            packageName: String,
            argRestart: Boolean,
            pids: List<Int>,
            arch: Deploy.Arch,
            overlayUpdate: JuggOverlayUpdate,
            device: IDevice,
            logger: ILogger,
            isPushOverlayOnly: Boolean,
        ): JuggOverlayId = nextOverlayId
    }

    private companion object {
        const val PACKAGE_NAME = "com.example.app"
    }
}
