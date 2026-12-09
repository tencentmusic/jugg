package com.sickworm.intellij.jugg.deploy.run

import com.sickworm.intellij.jugg.deploy.api.IDevice
import com.sickworm.intellij.jugg.deploy.api.AndroidVersion
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.project.Project
import com.sickworm.intellij.jugg.apk.ApkFileUnit
import com.sickworm.intellij.jugg.apk.ApkInfo
import com.sickworm.intellij.jugg.compiler.CompileOutput
import com.sickworm.intellij.jugg.compiler.CompileUiHandler
import com.sickworm.intellij.jugg.compiler.ICompileContext
import com.sickworm.intellij.jugg.deploy.DeployFileManager
import com.sickworm.intellij.jugg.deploy.DeployStateManager
import com.sickworm.intellij.jugg.deploy.IDeployHistoryManager
import com.sickworm.intellij.jugg.deploy.IDeployTargetManager
import com.sickworm.intellij.jugg.deploy.IDeviceAdb
import com.sickworm.intellij.jugg.deploy.data.ParsedDex
import com.sickworm.intellij.jugg.deploy.IJuggRunningTaskStatusManager
import com.sickworm.intellij.jugg.deploy.JuggDeployState
import com.sickworm.intellij.jugg.deploy.JuggRunningTaskStatusManager
import com.sickworm.intellij.jugg.deploy.instrument.AndroidTestRunSpec
import com.sickworm.intellij.jugg.deploy.run.applychanges.CustomApkInstallScriptException
import com.sickworm.intellij.jugg.deploy.run.flow.DeployStateRecover
import com.sickworm.intellij.jugg.deploy.run.flow.DeployRetryHandler
import com.sickworm.intellij.jugg.deploy.run.flow.IJuggDeployRunTaskExecutor
import com.sickworm.intellij.jugg.deploy.run.instrument.LibraryTestApkBackfillHelper
import com.sickworm.intellij.jugg.ide.bean.IProcessHandler
import com.sickworm.intellij.jugg.ide.bean.JuggSettings
import com.sickworm.intellij.jugg.mock.TestGlobal
import com.sickworm.intellij.jugg.compiler.context.CompileContextManager
import com.sickworm.intellij.jugg.JuggException
import com.sickworm.intellij.jugg.project.info.SigningConfig
import com.sickworm.intellij.jugg.project.runtime.TaskRunnerManager
import com.sickworm.intellij.jugg.project.dependency.IDependencyChangeManager
import com.sickworm.intellij.jugg.server.JuggServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Test
import org.mockito.Mockito
import org.mockito.kotlin.any
import org.mockito.kotlin.anyOrNull
import org.mockito.kotlin.argumentCaptor
import org.mockito.kotlin.eq
import org.mockito.kotlin.whenever
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Orchestration tests for [JuggDeployerHelper.deploy] early-exit branches.
 */
class JuggDeployerHelperDeployTest {

    @Test
    fun `deploy should stop retry and clear resource apk cache on direct out of memory failure`() {
        val device = device(apiLevel = 29)
        val apkInfo = apkInfo("/tmp/jugg-deploy-test/app.apk")
        val deployTargetManager = readyTargetManager(apkInfo)
        val deployStateManager = readyStateManager(device)
        val deployFileManager = Mockito.mock(DeployFileManager::class.java)
        Mockito.`when`(deployFileManager.getDeployData(Mockito.anyBoolean(), Mockito.anyBoolean()))
            .thenThrow(OutOfMemoryError("Java heap space"))
        val deployRetryHandler = Mockito.mock(DeployRetryHandler::class.java)

        val result = createHelper(
            deployTargetManager = deployTargetManager,
            deployStateManager = deployStateManager,
            deployFileManager = deployFileManager,
            deployRetryHandler = deployRetryHandler,
        ).deploy(DeployOptions(device = device, isLastDevice = true))

        assertFalse(result.isSuccess)
        assertFalse(result.isCanFallback)
        assertTrue(result.failedReason!!.contains("Restart Android Studio"))
        Mockito.verify(deployFileManager).clearResourceApkCache()
        Mockito.verifyNoInteractions(deployRetryHandler)
    }

    @Test
    fun `deploy should stop retry when deployer wraps out of memory failure`() {
        val device = device(apiLevel = 30)
        val apkInfo = apkInfo("/tmp/jugg-deploy-test/app.apk")
        val deployData = hotReloadDeployData(apkInfo, "WrappedOomTarget")
        val deployTargetManager = readyTargetManager(apkInfo)
        val deployStateManager = readyStateManager(device)
        val deployFileManager = Mockito.mock(DeployFileManager::class.java)
        val dependencyChangeManager = Mockito.mock(IDependencyChangeManager::class.java)
        Mockito.`when`(dependencyChangeManager.getRemovedLibraryFiles()).thenReturn(emptyList())
        val deployRetryHandler = Mockito.mock(DeployRetryHandler::class.java)
        val deployRunTaskExecutor = object : IJuggDeployRunTaskExecutor {
            override fun execute(request: JuggDeployRunTaskRequest): LaunchResult {
                throw RuntimeException("deployer failed", OutOfMemoryError("Java heap space"))
            }
        }

        val result = createHelper(
            deployTargetManager = deployTargetManager,
            deployStateManager = deployStateManager,
            deployFileManager = deployFileManager,
            dependencyChangeManager = dependencyChangeManager,
            deployRetryHandler = deployRetryHandler,
            deployRunTaskExecutor = deployRunTaskExecutor,
        ).deploy(
            DeployOptions(
                device = device,
                isLastDevice = true,
                retryDeployData = deployData,
            ),
        )

        assertFalse(result.isSuccess)
        assertFalse(result.isCanFallback)
        assertTrue(result.failedReason!!.contains("increase the IDE heap"))
        Mockito.verify(deployFileManager).clearResourceApkCache()
        Mockito.verifyNoInteractions(deployRetryHandler)
    }

    @Test
    fun `foreground app without deployable client should report direct deploy restart`() {
        val device = device(apiLevel = 30)
        val apkInfo = apkInfo("/tmp/jugg-deploy-test/app.apk")
        val deployData = hotReloadDeployData(apkInfo, "DirectDeployRestartTarget")
        val deployTargetManager = readyTargetManager(apkInfo)
        Mockito.`when`(deployTargetManager.isAppForeground(device)).thenReturn(true)
        val notReady = JuggDeployState(
            JuggDeployState.State.READY_INCREMENTAL_COMPILE,
            "Android Studio deployable client unavailable",
            IdeDeployState(
                IdeDeployState.State.NO_DEPLOYABLE_APP,
                "Android Studio deployable client unavailable",
            ),
        )
        val deployStateManager = Mockito.mock(DeployStateManager::class.java)
        Mockito.`when`(deployStateManager.updateDeployState()).thenReturn(notReady)
        Mockito.`when`(deployStateManager.getDeployState(device)).thenReturn(notReady)
        val dependencyChangeManager = Mockito.mock(IDependencyChangeManager::class.java)
        Mockito.`when`(dependencyChangeManager.getRemovedLibraryFiles()).thenReturn(emptyList())
        val deployStateRecover = Mockito.mock(DeployStateRecover::class.java)
        whenever(
            deployStateRecover.recoverDeployState(
                any(),
                anyOrNull(),
                any(),
                any(),
                any(),
                any(),
                any(),
                any(),
                eq(false),
            ),
        ).thenReturn(true to false)
        val logger = Mockito.mock(Logger::class.java)
        val deployRunTaskExecutor = object : IJuggDeployRunTaskExecutor {
            override fun execute(request: JuggDeployRunTaskRequest): LaunchResult {
                return LaunchResult(true, 0, null, emptyMap()).also { it.needsRestartApp = true }
            }
        }

        val helper = createHelper(
            deployTargetManager = deployTargetManager,
            deployStateManager = deployStateManager,
            dependencyChangeManager = dependencyChangeManager,
            deployStateRecover = deployStateRecover,
            deployRunTaskExecutor = deployRunTaskExecutor,
            logger = logger,
        )
        val oldDirectOverlayDeploy = JuggSettings.isEnableDirectOverlayDeploy
        JuggSettings.isEnableDirectOverlayDeploy = true
        try {
            val result = helper.deploy(
                DeployOptions(
                    device = device,
                    isLastDevice = false,
                    retryDeployData = deployData,
                ),
            )

            assertTrue(result.isSuccess)
            assertEquals(JuggDeployData.DeployType.HOT_FIX, result.deployType)
            Mockito.verify(logger).info(
                "App is running but not deployable by Android Studio. " +
                    "Direct Deploy will restart the app after deployment.",
            )
            Mockito.verify(logger, Mockito.never()).info("Direct Deploy restarted the app to apply changes.")
        } finally {
            JuggSettings.isEnableDirectOverlayDeploy = oldDirectOverlayDeploy
        }
    }

    @Test
    fun `deploy should not retry or fallback after custom install script failure`() {
        val device = device(apiLevel = 30)
        val apkInfo = apkInfo("/tmp/jugg-deploy-test/app.apk")
        val deployData = hotReloadDeployData(apkInfo, "CustomInstallTarget")
        val deployTargetManager = readyTargetManager(apkInfo)
        val deployStateManager = readyStateManager(device)
        val deployFileManager = Mockito.mock(DeployFileManager::class.java)
        val dependencyChangeManager = Mockito.mock(IDependencyChangeManager::class.java)
        Mockito.`when`(dependencyChangeManager.getRemovedLibraryFiles()).thenReturn(emptyList())
        val deployRetryHandler = Mockito.mock(DeployRetryHandler::class.java)
        val deployRunTaskExecutor = object : IJuggDeployRunTaskExecutor {
            override fun execute(request: JuggDeployRunTaskRequest): LaunchResult {
                throw CustomApkInstallScriptException(
                    "Custom APK install script failed with exit code 1.",
                    IllegalStateException("exit code 1"),
                )
            }
        }

        val result = createHelper(
            deployTargetManager = deployTargetManager,
            deployStateManager = deployStateManager,
            deployFileManager = deployFileManager,
            dependencyChangeManager = dependencyChangeManager,
            deployRetryHandler = deployRetryHandler,
            deployRunTaskExecutor = deployRunTaskExecutor,
        ).deploy(
            DeployOptions(
                device = device,
                isLastDevice = true,
                retryDeployData = deployData,
            ),
        )

        assertFalse(result.isSuccess)
        assertFalse(result.isCanFallback)
        assertTrue(result.failedReason!!.contains("Custom APK install script failed"))
        Mockito.verifyNoInteractions(deployRetryHandler)
    }

    @Test
    fun `invalid APK failure retries installation with custom script configured`() {
        val device = device(apiLevel = 30)
        val apk = apkInfo("/tmp/jugg-deploy-test/app.apk")
        val requests = mutableListOf<JuggDeployRunTaskRequest>()
        val executor = object : IJuggDeployRunTaskExecutor {
            override fun execute(request: JuggDeployRunTaskRequest): LaunchResult {
                requests.add(request)
                if (requests.size == 1) throw IllegalStateException("INSTALL_FAILED_INVALID_APK")
                return LaunchResult(true, 0, null, mapOf(apk.applicationId to "installed-overlay"))
            }
        }
        val environment = Mockito.mock(IDeployHost::class.java)
        val helper = createHelper(
            deployTargetManager = readyTargetManager(apk),
            deployStateManager = readyStateManager(device),
            deployRunTaskExecutor = executor,
            environment = environment,
        )

        val result = helper.deploy(DeployOptions(
            device = device,
            isLastDevice = true,
            isInstall = true,
            customApkInstallScript = "./install-system-app.sh",
        ))

        assertTrue(result.isSuccess)
        assertEquals(2, requests.size)
        assertTrue(requests.all { it.customApkInstallScript == "./install-system-app.sh" })
        Mockito.verify(environment).uninstall(eq(device), eq(apk.applicationId), any())
    }

    @Test
    fun `apk update failure should skip install and keep fallback for custom sign script`() {
        val device = device(apiLevel = 30)
        val projectDir = File("/tmp/jugg-deploy-test")
        val apkInfo = apkInfo(File(projectDir, "app.apk").path)
        val apkFile = apkInfo.files.first().apkFile
        val deployData = hotReloadDeployData(apkInfo, "CustomSignScriptTarget").copy(
            updateApkFiles = listOf(
                DeployItem(
                    name = "libcustom.so",
                    type = CompileOutput.Type.NativeLib,
                    checksum = 1L,
                    content = byteArrayOf(1),
                    apkPath = apkFile.path,
                    targetApkPaths = listOf(apkFile.path),
                ),
            ),
        )
        // No local signing config on the compile context, and the APK itself cannot be rewritten.
        val compileContext = Mockito.mock(ICompileContext::class.java).also {
            Mockito.`when`(it.projectDir).thenReturn(projectDir)
            Mockito.`when`(it.androidHome).thenReturn(File(projectDir, "sdk"))
            Mockito.`when`(it.cmdCompileEnv).thenReturn(emptyList())
        }
        val deployRunTaskExecutor = Mockito.mock(IJuggDeployRunTaskExecutor::class.java)
        Mockito.`when`(deployRunTaskExecutor.execute(any())).thenReturn(LaunchResult(true, 0, null, emptyMap()))

        val result = createHelper(
            deployTargetManager = readyTargetManager(apkInfo),
            deployStateManager = readyStateManager(device),
            compileContext = compileContext,
            deployRunTaskExecutor = deployRunTaskExecutor,
        ).deploy(
            DeployOptions(
                device = device,
                isLastDevice = true,
                retryDeployData = deployData,
                customApkSignScript = "./scripts/sign-system-apk.sh",
            ),
        )

        assertFalse(result.isSuccess)
        assertTrue(result.isCanFallback)
        assertFalse(
            "APK update should not be rejected for the missing local signing config: ${result.failedReason}",
            result.failedReason.orEmpty().contains("signing config"),
        )
        Mockito.verifyNoInteractions(deployRunTaskExecutor)
    }

    @Test
    fun `deploy diagnostics redact custom installation command`() {
        val script = "./install-app.sh --token=private-value"
        val signScript = "./sign-app.sh --token=private-sign-value"
        val options = DeployOptions(
            device = device(apiLevel = 30),
            isLastDevice = true,
            customApkInstallScript = script,
            customApkSignScript = signScript,
        )

        assertFalse(options.toSafeString().contains(script))
        assertFalse(options.toSafeString().contains("private-value"))
        assertTrue(options.toSafeString().contains("customApkInstallScript=(configured)"))
        assertFalse(options.toSafeString().contains(signScript))
        assertFalse(options.toSafeString().contains("private-sign-value"))
        assertTrue(options.toSafeString().contains("customApkSignScript=(configured)"))
    }

    @Test
    fun `deploy should fail immediately when process handler is canceled`() {
        val device = Mockito.mock(IDevice::class.java)
        val processHandler = Mockito.mock(IProcessHandler::class.java)
        Mockito.`when`(processHandler.isCanceled).thenReturn(true)

        val deployStateManager = Mockito.mock(DeployStateManager::class.java)
        Mockito.`when`(deployStateManager.updateDeployState()).thenReturn(JuggDeployState.READY)

        val helper = createHelper(deployStateManager = deployStateManager)
        val result = helper.deploy(
            DeployOptions(
                device = device,
                isLastDevice = true,
                processHandler = processHandler,
            ),
        )

        assertFalse(result.isSuccess)
        assertEquals("deploy canceled", result.failedReason)
    }

    @Test
    fun `deploy should fail when incremental deploy has no connected device`() {
        val device = Mockito.mock(IDevice::class.java)
        val deployTargetManager = Mockito.mock(IDeployTargetManager::class.java)
        Mockito.`when`(deployTargetManager.hasDevice).thenReturn(false)

        val deployStateManager = Mockito.mock(DeployStateManager::class.java)
        Mockito.`when`(deployStateManager.updateDeployState()).thenReturn(JuggDeployState.READY)

        val helper = createHelper(
            deployTargetManager = deployTargetManager,
            deployStateManager = deployStateManager,
        )
        val result = helper.deploy(
            DeployOptions(device = device, isLastDevice = true, isInstall = false),
        )

        assertFalse(result.isSuccess)
        assertEquals("no device connected", result.failedReason)
    }

    @Test
    fun `deploy should use request-scoped device when selected devices are empty`() {
        val device = device(apiLevel = 30)
        Mockito.`when`(device.isOnline).thenReturn(true)
        Mockito.`when`(device.serialNumber).thenReturn("device-B")
        val apkInfo = apkInfo("/tmp/jugg-deploy-test/app.apk")
        val deployData = hotReloadDeployData(apkInfo, "ExplicitDeviceTarget")
        val deployTargetManager = Mockito.mock(IDeployTargetManager::class.java)
        Mockito.`when`(deployTargetManager.hasDevice).thenReturn(false)
        Mockito.`when`(deployTargetManager.getSelectedDevices())
            .thenThrow(IllegalStateException("Selected device device-A is not online."))
        Mockito.`when`(deployTargetManager.getApks()).thenReturn(listOf(apkInfo))

        val deployStateManager = Mockito.mock(DeployStateManager::class.java)
        Mockito.`when`(deployStateManager.updateDeployState())
            .thenThrow(IllegalStateException("Selected device device-A is not online."))
        Mockito.`when`(deployStateManager.updateDeployState(device)).thenReturn(JuggDeployState.READY)
        Mockito.`when`(deployStateManager.getDeployState(device)).thenReturn(JuggDeployState.READY)

        val deployFileManager = Mockito.mock(DeployFileManager::class.java)
        Mockito.`when`(deployFileManager.getStagingFiles()).thenReturn(emptyList())
        val dependencyChangeManager = Mockito.mock(IDependencyChangeManager::class.java)
        Mockito.`when`(dependencyChangeManager.getRemovedLibraryFiles()).thenReturn(emptyList())
        val deployRunTaskExecutor = object : IJuggDeployRunTaskExecutor {
            override fun execute(request: JuggDeployRunTaskRequest): LaunchResult {
                return LaunchResult(true, 0, null, emptyMap())
            }
        }

        val result = createHelper(
            deployTargetManager = deployTargetManager,
            deployStateManager = deployStateManager,
            deployFileManager = deployFileManager,
            dependencyChangeManager = dependencyChangeManager,
            deployRunTaskExecutor = deployRunTaskExecutor,
        ).deploy(
            DeployOptions(
                device = device,
                isLastDevice = true,
                isInstall = false,
                retryDeployData = deployData,
            ),
        )

        assertTrue(result.failedReason, result.isSuccess)
        Mockito.verify(deployStateManager).updateDeployState(device)
        Mockito.verify(deployStateManager, Mockito.never()).updateDeployState()
    }

    @Test
    fun `deploy should fail when request-scoped device is offline even if another device is selected`() {
        val device = device(apiLevel = 30)
        Mockito.`when`(device.isOnline).thenReturn(false)
        val apkInfo = apkInfo("/tmp/jugg-deploy-test/app.apk")
        val deployTargetManager = readyTargetManager(apkInfo)
        val deployStateManager = readyStateManager(device)
        Mockito.`when`(deployStateManager.updateDeployState(device)).thenReturn(JuggDeployState.READY)

        val result = createHelper(
            deployTargetManager = deployTargetManager,
            deployStateManager = deployStateManager,
        ).deploy(
            DeployOptions(device = device, isLastDevice = true, isInstall = false),
        )

        assertFalse(result.isSuccess)
        assertEquals("no device connected", result.failedReason)
    }

    @Test
    fun `deploy should fail when warm up requested but device is not deploy ready`() {
        val device = Mockito.mock(IDevice::class.java)
        Mockito.`when`(device.isOnline).thenReturn(true)
        val deployTargetManager = Mockito.mock(IDeployTargetManager::class.java)
        Mockito.`when`(deployTargetManager.hasDevice).thenReturn(true)

        val notReady = JuggDeployState(
            JuggDeployState.State.READY_INCREMENTAL_COMPILE,
            "not ready",
            IdeDeployState.ok,
        )
        val deployStateManager = Mockito.mock(DeployStateManager::class.java)
        Mockito.`when`(deployStateManager.updateDeployState(device)).thenReturn(notReady)
        Mockito.`when`(deployStateManager.getDeployState(device)).thenReturn(notReady)

        val helper = createHelper(
            deployTargetManager = deployTargetManager,
            deployStateManager = deployStateManager,
        )
        val result = helper.deploy(
            DeployOptions(device = device, isLastDevice = true, isWarmUp = true),
        )

        assertFalse(result.isSuccess)
        assertEquals("device not ready to warm up", result.failedReason)
    }

    @Test
    fun `deploy should recover when device is ready deploy but project switched this run`() {
        val device = Mockito.mock(IDevice::class.java)
        Mockito.`when`(device.isOnline).thenReturn(true)
        val androidVersion = Mockito.mock(AndroidVersion::class.java)
        Mockito.`when`(androidVersion.apiLevel).thenReturn(30)
        Mockito.`when`(device.version).thenReturn(androidVersion)
        val deployTargetManager = Mockito.mock(IDeployTargetManager::class.java)
        Mockito.`when`(deployTargetManager.hasDevice).thenReturn(true)
        Mockito.`when`(deployTargetManager.getApks()).thenReturn(listOf(apkInfo("/tmp/jugg-deploy-test/app.apk")))

        val deployStateManager = Mockito.mock(DeployStateManager::class.java)
        Mockito.`when`(deployStateManager.updateDeployState(device)).thenReturn(JuggDeployState.READY)
        Mockito.`when`(deployStateManager.getDeployState(device)).thenReturn(JuggDeployState.READY)

        val deployFileManager = Mockito.mock(DeployFileManager::class.java)
        val emptyDeployData = JuggDeployData(
            apks = listOf(apkInfo("/tmp/jugg-deploy-test/app.apk")),
            newClasses = emptyList(),
            hotFixModifiedClasses = emptyList(),
            hotReloadModifiedClasses = emptyList(),
            effectedClassNodes = emptyList(),
            overlays = emptyList(),
            parsedDex = ParsedDex.EMPTY,
            isFullRes = false,
            isWarmUp = false,
        )
        Mockito.`when`(deployFileManager.getDeployData(Mockito.anyBoolean(), Mockito.anyBoolean())).thenReturn(emptyDeployData)
        Mockito.`when`(deployFileManager.getStagingFiles()).thenReturn(emptyList())

        val dependencyChangeManager = Mockito.mock(IDependencyChangeManager::class.java)
        Mockito.`when`(dependencyChangeManager.getRemovedLibraryFiles()).thenReturn(emptyList())

        val statusManager = JuggRunningTaskStatusManager().apply {
            isProjectSwitchedThisRun = true
        }
        val recoverInvokeCount = intArrayOf(0)
        val deployStateRecover = object : DeployStateRecover(
            deployTargetManager = deployTargetManager,
            deployFileManager = deployFileManager,
            deployHistoryManager = Mockito.mock(IDeployHistoryManager::class.java),
            deployStateManager = deployStateManager,
            deployRunHost = Mockito.mock(com.sickworm.intellij.jugg.deploy.run.flow.IJuggDeployHelperRunHost::class.java),
            deploymentService = Mockito.mock(com.sickworm.intellij.jugg.deploy.IJuggDeploymentService::class.java),
            environment = TestDeployEnvironment(),
            logger = TestGlobal.getLogger(),
        ) {
            override fun recoverDeployState(
                device: IDevice,
                progress: DeployProgress?,
                isNeedDryDeployFirst: Boolean,
                isSkipExceptOverlayCheck: Boolean,
                isInstallUpdateApk: Boolean,
                compileUiHandler: com.sickworm.intellij.jugg.compiler.CompileUiHandler,
                allowDirectOverlayRecover: Boolean,
                customApkInstallScript: String,
                isCleanReinstall: Boolean,
            ): Pair<Boolean, Boolean> {
                recoverInvokeCount[0]++
                return true to false
            }
        }

        val deployRunTaskExecutor = Mockito.mock(IJuggDeployRunTaskExecutor::class.java)
        Mockito.`when`(deployRunTaskExecutor.execute(org.mockito.kotlin.any())).thenReturn(LaunchResult(true, 0, null, emptyMap()))

        val helper = createHelper(
            deployTargetManager = deployTargetManager,
            deployStateManager = deployStateManager,
            deployFileManager = deployFileManager,
            dependencyChangeManager = dependencyChangeManager,
            juggRunningTaskStatusManager = statusManager,
            deployStateRecover = deployStateRecover,
            deployRunTaskExecutor = deployRunTaskExecutor,
        )
        val result = helper.deploy(
            DeployOptions(device = device, isLastDevice = true, isInstall = false),
        )

        assertTrue("recover not invoked, failedReason=${result.failedReason}", recoverInvokeCount[0] == 1)
        assertTrue(result.isSuccess)
    }

    @Test
    fun `recover failure after custom install script allows fallback`() {
        val device = device(apiLevel = 30)
        val apkInfo = apkInfo("/tmp/jugg-deploy-test/app.apk")
        val deployData = hotReloadDeployData(apkInfo, "RecoverAfterCustomInstall")
        val deployTargetManager = readyTargetManager(apkInfo)
        val deployStateManager = readyStateManager(device)
        val statusManager = JuggRunningTaskStatusManager().apply {
            isProjectSwitchedThisRun = true
        }
        val deployStateRecover = Mockito.mock(DeployStateRecover::class.java)
        whenever(
            deployStateRecover.recoverDeployState(
                any(),
                anyOrNull(),
                any(),
                any(),
                any(),
                any(),
                any(),
                any(),
                eq(false),
            ),
        ).thenReturn(false to false)

        val result = createHelper(
            deployTargetManager = deployTargetManager,
            deployStateManager = deployStateManager,
            juggRunningTaskStatusManager = statusManager,
            deployStateRecover = deployStateRecover,
        ).deploy(
            DeployOptions(
                device = device,
                isLastDevice = true,
                retryDeployData = deployData,
                customApkInstallScript = "./install-system-app.sh",
            ),
        )

        assertFalse(result.isSuccess)
        assertTrue(result.isCanFallback)
        assertEquals("Try recover deploy state failed.", result.failedReason)
    }

    @Test
    fun `deploy should pass pending hot reload deployData to retry when runTask throws instrumentation failed`() {
        val device = Mockito.mock(IDevice::class.java)
        Mockito.`when`(device.isOnline).thenReturn(true)
        val apkInfo = apkInfo("/tmp/jugg-deploy-test/app.apk")
        val hotReloadDeployData = hotReloadDeployData(apkInfo, "WeMusicApplicationLike")

        val deployTargetManager = Mockito.mock(IDeployTargetManager::class.java)
        Mockito.`when`(deployTargetManager.hasDevice).thenReturn(true)
        Mockito.`when`(deployTargetManager.getApks()).thenReturn(listOf(apkInfo))

        val deployState = JuggDeployState.READY
        val deployStateManager = Mockito.mock(DeployStateManager::class.java)
        Mockito.`when`(deployStateManager.updateDeployState(device)).thenReturn(deployState)
        Mockito.`when`(deployStateManager.getDeployState(device)).thenReturn(deployState)

        val deployFileManager = Mockito.mock(DeployFileManager::class.java)
        Mockito.`when`(deployFileManager.getDeployData(Mockito.anyBoolean(), Mockito.anyBoolean()))
            .thenReturn(hotReloadDeployData)

        val deployRetryHandler = Mockito.mock(DeployRetryHandler::class.java)
        var retryDeployData: JuggDeployData? = null
        whenever(
            deployRetryHandler.tryRetry(
                any(),
                any(),
                any(),
                any(),
            ),
        ).thenAnswer { invocation ->
            val reason = invocation.getArgument<String>(3)
            if (reason.contains("INSTRUMENTATION_FAILED")) {
                retryDeployData = invocation.getArgument(2)
                DeployTaskResult(isSuccess = true, costTime = 1L)
            } else {
                null
            }
        }

        val deployRunTaskExecutor = object : IJuggDeployRunTaskExecutor {
            override fun execute(request: JuggDeployRunTaskRequest): LaunchResult {
                throw JuggException.applyChangesFailed(
                    LaunchResult(false, 1, "INSTRUMENTATION_FAILED: test failure", emptyMap()),
                )
            }
        }

        val dependencyChangeManager = Mockito.mock(IDependencyChangeManager::class.java)
        Mockito.`when`(dependencyChangeManager.getRemovedLibraryFiles()).thenReturn(emptyList())

        val helper = createHelper(
            deployTargetManager = deployTargetManager,
            deployStateManager = deployStateManager,
            deployFileManager = deployFileManager,
            dependencyChangeManager = dependencyChangeManager,
            deployRetryHandler = deployRetryHandler,
            deployRunTaskExecutor = deployRunTaskExecutor,
        )
        val result = helper.deploy(
            DeployOptions(
                device = device,
                isLastDevice = true,
                isInstall = false,
                retryDeployData = hotReloadDeployData,
            ),
        )

        assertTrue(result.isSuccess)
        assertNotNull(retryDeployData)
        assertFalse(retryDeployData!!.isInstall)
        assertEquals(listOf("WeMusicApplicationLike"), retryDeployData!!.hotReloadModifiedClasses.map { it.name })
    }

    @Test
    fun `deploy should commit state when androidTest fails after successful deploy`() {
        val device = Mockito.mock(IDevice::class.java)
        Mockito.`when`(device.isOnline).thenReturn(true)
        val androidVersion = Mockito.mock(AndroidVersion::class.java)
        Mockito.`when`(androidVersion.apiLevel).thenReturn(30)
        Mockito.`when`(device.version).thenReturn(androidVersion)
        val apkInfo = apkInfo("/tmp/jugg-deploy-test/app.apk")
        val deployData = hotReloadDeployData(apkInfo, "PlayerPlayButtonGeneratedTest")
        val overlayIds = mapOf("com.example.app" to "overlay-id")

        val deployTargetManager = Mockito.mock(IDeployTargetManager::class.java)
        Mockito.`when`(deployTargetManager.hasDevice).thenReturn(true)
        Mockito.`when`(deployTargetManager.getApks()).thenReturn(listOf(apkInfo))

        val deployState = JuggDeployState.READY
        val deployStateManager = Mockito.mock(DeployStateManager::class.java)
        Mockito.`when`(deployStateManager.updateDeployState(device)).thenReturn(deployState)
        Mockito.`when`(deployStateManager.getDeployState(device)).thenReturn(deployState)

        val deployFileManager = Mockito.mock(DeployFileManager::class.java)
        Mockito.`when`(deployFileManager.getDeployData(Mockito.anyBoolean(), Mockito.anyBoolean()))
            .thenReturn(deployData)
        Mockito.`when`(deployFileManager.getStagingFiles()).thenReturn(emptyList())

        val deployHistoryManager = Mockito.mock(IDeployHistoryManager::class.java)
        val dependencyChangeManager = Mockito.mock(IDependencyChangeManager::class.java)
        Mockito.`when`(dependencyChangeManager.getRemovedLibraryFiles()).thenReturn(emptyList())

        val deployRunTaskExecutor = Mockito.mock(IJuggDeployRunTaskExecutor::class.java)
        Mockito.`when`(deployRunTaskExecutor.execute(org.mockito.kotlin.any()))
            .thenReturn(LaunchResult(false, 1, "Instrumentation test run reported failures.", overlayIds))

        val helper = createHelper(
            deployTargetManager = deployTargetManager,
            deployStateManager = deployStateManager,
            deployFileManager = deployFileManager,
            deployHistoryManager = deployHistoryManager,
            dependencyChangeManager = dependencyChangeManager,
            deployRunTaskExecutor = deployRunTaskExecutor,
        )

        val result = helper.deploy(
            DeployOptions(
                device = device,
                isLastDevice = true,
                isInstall = false,
                androidTestRunSpec = AndroidTestRunSpec("com.example.PlayerPlayButtonGeneratedTest", null),
            ),
        )

        assertFalse(result.isSuccess)
        assertEquals("Instrumentation test run reported failures.", result.failedReason)
        Mockito.verify(deployHistoryManager).updateHistoryOnAfterDeployed(emptyList())
        Mockito.verify(deployFileManager).commit(deployData)
        Mockito.verify(deployHistoryManager).lastDeployOverlayIds = overlayIds
    }

    @Test
    fun `embeddedToApk should return failure and commit state when androidTest fails after install`() {
        val tempDir = Files.createTempDirectory("jugg-embedded-androidtest").toFile()
        try {
            val (apkInfo, compileContext) = createEmbeddedApkFixture(tempDir)
            val device = device(apiLevel = 30)
            val incDeployData = hotReloadDeployData(apkInfo, "EmbeddedAndroidTestTarget")
            val overlayIds = mapOf("com.example.app" to "embedded-overlay-id")

            val deployFileManager = Mockito.mock(DeployFileManager::class.java).also {
                Mockito.`when`(it.getDeployData(Mockito.anyBoolean(), Mockito.anyBoolean())).thenReturn(incDeployData)
                Mockito.`when`(it.getDeployedFiles()).thenReturn(emptyList())
                Mockito.`when`(it.getStagingFiles()).thenReturn(emptyList())
            }
            val deployHistoryManager = Mockito.mock(IDeployHistoryManager::class.java)
            val deployRunTaskExecutor = Mockito.mock(IJuggDeployRunTaskExecutor::class.java)
            Mockito.`when`(deployRunTaskExecutor.execute(any()))
                .thenReturn(LaunchResult(false, 1, "Instrumentation test run reported failures.", overlayIds))

            val result = createHelper(
                deployTargetManager = readyTargetManager(apkInfo),
                deployStateManager = readyStateManager(device),
                deployFileManager = deployFileManager,
                deployHistoryManager = deployHistoryManager,
                deployRunTaskExecutor = deployRunTaskExecutor,
                compileContext = compileContext,
            ).deploy(
                DeployOptions(
                    device = device,
                    isLastDevice = true,
                    isInstall = false,
                    isCleanReinstall = false,
                    androidTestRunSpec = AndroidTestRunSpec("com.example.EmbeddedTest", null),
                ),
            )

            assertFalse(result.isSuccess)
            assertEquals("Instrumentation test run reported failures.", result.failedReason)
            Mockito.verify(deployHistoryManager).updateHistoryOnAfterDeployed(emptyList())
            Mockito.verify(deployFileManager).commit(incDeployData)
            Mockito.verify(deployHistoryManager, Mockito.atLeastOnce()).lastDeployOverlayIds = overlayIds
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `embeddedToApk should return failure without committing state when launch fails without androidTest`() {
        val tempDir = Files.createTempDirectory("jugg-embedded-launch-fail").toFile()
        try {
            val (apkInfo, compileContext) = createEmbeddedApkFixture(tempDir)
            val device = device(apiLevel = 30)
            val incDeployData = hotReloadDeployData(apkInfo, "EmbeddedLaunchFailTarget")
            val overlayIds = mapOf("com.example.app" to "embedded-overlay-id")

            val deployFileManager = Mockito.mock(DeployFileManager::class.java).also {
                Mockito.`when`(it.getDeployData(Mockito.anyBoolean(), Mockito.anyBoolean())).thenReturn(incDeployData)
                Mockito.`when`(it.getDeployedFiles()).thenReturn(emptyList())
                Mockito.`when`(it.getStagingFiles()).thenReturn(emptyList())
            }
            val deployHistoryManager = Mockito.mock(IDeployHistoryManager::class.java)
            val deployRunTaskExecutor = Mockito.mock(IJuggDeployRunTaskExecutor::class.java)
            Mockito.`when`(deployRunTaskExecutor.execute(any()))
                .thenReturn(LaunchResult(false, 1, "Embedded launch failed.", overlayIds))

            val result = createHelper(
                deployTargetManager = readyTargetManager(apkInfo),
                deployStateManager = readyStateManager(device),
                deployFileManager = deployFileManager,
                deployHistoryManager = deployHistoryManager,
                deployRunTaskExecutor = deployRunTaskExecutor,
                compileContext = compileContext,
            ).deploy(
                DeployOptions(
                    device = device,
                    isLastDevice = true,
                    isInstall = false,
                    isCleanReinstall = false,
                    androidTestRunSpec = null,
                ),
            )

            assertFalse(result.isSuccess)
            assertEquals("Embedded launch failed.", result.failedReason)
            Mockito.verify(deployHistoryManager, Mockito.never()).updateHistoryOnAfterDeployed(any())
            Mockito.verify(deployFileManager, Mockito.never()).commit(any())
            Mockito.verify(deployHistoryManager, Mockito.never()).lastDeployOverlayIds = any()
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `runRecoverDeployTask should update overlay ids after install recover succeeds`() {
        val device = Mockito.mock(IDevice::class.java)
        val overlayIds = mapOf("com.example.app" to "install-overlay-id")
        val deployHistoryManager = Mockito.mock(IDeployHistoryManager::class.java)
        val deployRunTaskExecutor = Mockito.mock(IJuggDeployRunTaskExecutor::class.java)
        Mockito.`when`(deployRunTaskExecutor.execute(org.mockito.kotlin.any()))
            .thenReturn(LaunchResult(true, 0, null, overlayIds))

        val helper = createHelper(
            deployHistoryManager = deployHistoryManager,
            deployRunTaskExecutor = deployRunTaskExecutor,
        )

        helper.runRecoverDeployTask(
            device = device,
            data = JuggDeployData.forInstall(listOf(apkInfo("/tmp/jugg-deploy-test/app.apk"))),
            isSkipExceptOverlayCheck = false,
            compileUiHandler = com.sickworm.intellij.jugg.compiler.CompileUiHandler.DEFAULT,
            deferPostDeployLaunch = true,
            isAllowDirectOverlayDeploy = true,
        )

        Mockito.verify(deployHistoryManager).lastDeployOverlayIds = overlayIds
    }

    @Test
    fun `install deploy should run task with library test apk backfilled data`() {
        val device = Mockito.mock(IDevice::class.java)
        val appApk = apkInfo("/tmp/jugg-deploy-test/app.apk")
        val testApk = ApkInfo(
            files = listOf(ApkFileUnit("com.example.app.test", "", true, File("/tmp/jugg-deploy-test/app-test.apk"))),
            applicationId = "com.example.app.test",
            instrumentationTargetPackage = "com.example.app",
        )
        val deployTargetManager = Mockito.mock(IDeployTargetManager::class.java)
        Mockito.`when`(deployTargetManager.getApks()).thenReturn(listOf(appApk))

        val deployStateManager = Mockito.mock(DeployStateManager::class.java)
        Mockito.`when`(deployStateManager.updateDeployState()).thenReturn(JuggDeployState.READY)

        val backfillHelper = Mockito.mock(LibraryTestApkBackfillHelper::class.java)
        Mockito.`when`(
            backfillHelper.backfillIfNeeded(
                spec = anyOrNull(),
                data = any(),
                uiHandler = any(),
                installBackfilledApks = any(),
            )
        ).thenReturn(JuggDeployData.forInstall(listOf(appApk, testApk)))

        val deployRunTaskExecutor = Mockito.mock(IJuggDeployRunTaskExecutor::class.java)
        Mockito.`when`(deployRunTaskExecutor.execute(any()))
            .thenReturn(LaunchResult(true, 0, null, emptyMap()))

        val helper = createHelper(
            deployTargetManager = deployTargetManager,
            deployStateManager = deployStateManager,
            libraryTestApkBackfillHelper = backfillHelper,
            deployRunTaskExecutor = deployRunTaskExecutor,
        )
        val result = helper.deploy(
            DeployOptions(
                device = device,
                isLastDevice = true,
                isInstall = true,
                androidTestRunSpec = AndroidTestRunSpec(null, null, sourcePath = "/tmp/jugg-deploy-test/library1/src/androidTest/FooTest.kt"),
            ),
        )

        val requestCaptor = argumentCaptor<JuggDeployRunTaskRequest>()
        Mockito.verify(deployRunTaskExecutor).execute(requestCaptor.capture())
        assertTrue(result.isSuccess)
        assertEquals(
            listOf("com.example.app", "com.example.app.test"),
            requestCaptor.firstValue.data.apks.map { it.applicationId },
        )
    }

    @Test
    fun `clean reinstall clears data before full build installation`() {
        assertCleanReinstall(isInstall = true, expectedTasks = listOf("clear", "install"))
    }

    @Test
    fun `clean reinstall clears data then reinstalls and replays incremental output`() {
        assertCleanReinstall(isInstall = false, expectedTasks = listOf("clear", "install", "replay"))
    }

    @Test
    fun `retry after clean reinstall replays without clearing app data again`() {
        assertCleanReinstall(isInstall = false, expectedTasks = listOf("clear", "install", "replay", "replay"),
            failFirstReplay = true)
    }

    @Test
    fun `history clean reinstall skips clearAppData and clears flag when app is not installed`() {
        val device = device(apiLevel = 30)
        val apk = apkInfo("/tmp/jugg-deploy-test/app.apk")
        val targets = readyTargetManager(apk)
        Mockito.`when`(targets.getPackageName()).thenReturn(apk.applicationId)
        Mockito.`when`(targets.isAppInstalled(device)).thenReturn(false)
        val notReady = JuggDeployState(
            JuggDeployState.State.READY_INCREMENTAL_COMPILE,
            "App not installed",
            IdeDeployState(IdeDeployState.State.NO_DEPLOYABLE_APP, "App not installed"),
        )
        val stateManager = Mockito.mock(DeployStateManager::class.java).also {
            Mockito.`when`(it.updateDeployState(device)).thenReturn(notReady)
            Mockito.`when`(it.getDeployState(device)).thenReturn(notReady)
        }
        val historyManager = object : IDeployHistoryManager by com.sickworm.intellij.jugg.deploy.run.deployflow.DeployFlowTestHistoryManager() {
            override var lastDeployOverlayIds: Map<String, String> = mapOf(apk.applicationId to "cleanAndReinstall")
            override var isCleanAndReinstall: Boolean
                get() = lastDeployOverlayIds.any { it.value == "cleanAndReinstall" }
                set(value) {
                    require(value) { "isCleanAndReinstall can only be set to true" }
                    lastDeployOverlayIds = lastDeployOverlayIds.mapValues { "cleanAndReinstall" }
                }
        }
        val files = Mockito.mock(DeployFileManager::class.java)
        Mockito.`when`(files.getDeployData(Mockito.anyBoolean(), Mockito.anyBoolean()))
            .thenReturn(hotReloadDeployData(apk, "HistoryCleanReinstallUninstalledTarget"))
        val dependencies = Mockito.mock(IDependencyChangeManager::class.java)
        Mockito.`when`(dependencies.getRemovedLibraryFiles()).thenReturn(emptyList())
        val adb = Mockito.mock(IDeviceAdb::class.java)
        whenever(adb.execAdbShellScript(any())).thenReturn("")
        val environment = Mockito.spy(TestDeployEnvironment(adb = adb, isDirectOverlayEnabled = true))
        Mockito.doThrow(IllegalStateException("Standalone clear app data failed for ${apk.applicationId}: Failed"))
            .`when`(environment).clearAppData(eq(device), eq(apk.applicationId), any())
        val steps = mutableListOf<String>()
        val executor = object : IJuggDeployRunTaskExecutor {
            override fun execute(request: JuggDeployRunTaskRequest): LaunchResult {
                steps.add(when {
                    request.data.isInstall -> "install"
                    request.data.isRecoverReplayAfterReinstall -> "replay"
                    else -> "unexpected deploy"
                })
                return LaunchResult(true, 0, null, mapOf(apk.applicationId to "fresh-overlay"))
            }
        }

        val result = createHelper(
            deployTargetManager = targets,
            deployStateManager = stateManager,
            deployFileManager = files,
            dependencyChangeManager = dependencies,
            deployHistoryManager = historyManager,
            environment = environment,
            deployRunTaskExecutor = executor,
        ).deploy(DeployOptions(device = device, isLastDevice = true, isInstall = false, isCleanReinstall = false))

        assertTrue(result.failedReason, result.isSuccess)
        assertEquals(listOf("install", "replay"), steps)
        assertFalse(historyManager.isCleanAndReinstall)
        assertEquals(mapOf(apk.applicationId to "fresh-overlay"), historyManager.lastDeployOverlayIds)
        Mockito.verify(environment, Mockito.never()).clearAppData(any(), any(), any())
    }

    private fun assertCleanReinstall(
        isInstall: Boolean, expectedTasks: List<String>, failFirstReplay: Boolean = false,
    ) {
        val device = device(apiLevel = 30)
        val apk = apkInfo("/tmp/jugg-deploy-test/app.apk")
        val targets = readyTargetManager(apk)
        Mockito.`when`(targets.getPackageName()).thenReturn(apk.applicationId)
        Mockito.`when`(targets.isAppInstalled(device)).thenReturn(true)
        val files = Mockito.mock(DeployFileManager::class.java)
        Mockito.`when`(files.getDeployData(Mockito.anyBoolean(), Mockito.anyBoolean()))
            .thenReturn(hotReloadDeployData(apk, "CleanReinstallTarget"))
        val dependencies = Mockito.mock(IDependencyChangeManager::class.java)
        Mockito.`when`(dependencies.getRemovedLibraryFiles()).thenReturn(emptyList())
        val steps = mutableListOf<String>()
        val adb = Mockito.mock(IDeviceAdb::class.java)
        whenever(adb.execAdbShellScript(any())).thenReturn("")
        val environment = Mockito.spy(TestDeployEnvironment(adb = adb))
        Mockito.doAnswer {
            steps.add("clear")
            null
        }.`when`(environment).clearAppData(eq(device), eq(apk.applicationId), any())
        val executor = object : IJuggDeployRunTaskExecutor {
            override fun execute(request: JuggDeployRunTaskRequest): LaunchResult {
                steps.add(when {
                    request.data.isInstall -> "install"
                    request.data.isRecoverReplayAfterReinstall -> "replay"
                    else -> "unexpected deploy"
                })
                if (failFirstReplay && !request.data.isInstall && steps.size == 3) {
                    throw IllegalStateException("JVMTI_ERROR_UNMODIFIABLE_CLASS")
                }
                return LaunchResult(true, 0, null, emptyMap())
            }
        }
        val result = createHelper(
            deployTargetManager = targets, deployStateManager = readyStateManager(device), deployFileManager = files,
            dependencyChangeManager = dependencies, environment = environment, deployRunTaskExecutor = executor,
        ).deploy(DeployOptions(device = device, isLastDevice = true, isInstall = isInstall, isCleanReinstall = true))

        assertTrue(result.failedReason, result.isSuccess)
        assertEquals(expectedTasks, steps)
    }

    private fun apkInfo(apkPath: String): ApkInfo {
        return ApkInfo(
            files = listOf(ApkFileUnit("com.example.app", "", true, File(apkPath))),
            applicationId = "com.example.app",
        )
    }

    private fun createEmbeddedApkFixture(tempDir: File): Pair<ApkInfo, ICompileContext> {
        val apkFile = File(tempDir, "app.apk")
        ZipOutputStream(FileOutputStream(apkFile)).use { zip ->
            zip.putNextEntry(ZipEntry("AndroidManifest.xml"))
            zip.write(byteArrayOf(1, 2, 3))
            zip.closeEntry()
        }
        val sdkDir = File(tempDir, "sdk")
        val buildToolsDir = File(sdkDir, "build-tools/34.0.0").apply { mkdirs() }
        File(buildToolsDir, "zipalign").apply {
            writeText("#!/bin/sh\ncp \"$3\" \"$4\"\n")
            setExecutable(true)
        }
        File(buildToolsDir, "apksigner").apply {
            writeText("#!/bin/sh\nexit 0\n")
            setExecutable(true)
        }
        val keystoreFile = File(tempDir, "debug.keystore").apply { writeBytes(byteArrayOf(0)) }
        val signingConfig = SigningConfig(
            configName = "debug",
            keystore = keystoreFile,
            storePassword = "android",
            keyAlias = "androiddebugkey",
            keyPassword = "android",
            storeType = "jks",
            enableV1Signing = true,
            enableV2Signing = true,
            enableV3Signing = false,
            enableV4Signing = false,
            isSigningReady = true,
        )
        val apkInfo = apkInfo(apkFile.path)
        val compileContext = Mockito.mock(ICompileContext::class.java).also {
            Mockito.`when`(it.isDebuggable).thenReturn(false)
            Mockito.`when`(it.projectDir).thenReturn(tempDir)
            Mockito.`when`(it.androidHome).thenReturn(sdkDir)
            Mockito.`when`(it.cmdCompileEnv).thenReturn(emptyList())
            Mockito.`when`(it.getSigningConfig(any())).thenReturn(signingConfig)
        }
        return apkInfo to compileContext
    }

    private fun device(apiLevel: Int): IDevice {
        val device = Mockito.mock(IDevice::class.java)
        val version = Mockito.mock(AndroidVersion::class.java)
        Mockito.`when`(version.apiLevel).thenReturn(apiLevel)
        Mockito.`when`(device.version).thenReturn(version)
        Mockito.`when`(device.isOnline).thenReturn(true)
        return device
    }

    private fun readyTargetManager(apkInfo: ApkInfo): IDeployTargetManager {
        return Mockito.mock(IDeployTargetManager::class.java).also {
            Mockito.`when`(it.hasDevice).thenReturn(true)
            Mockito.`when`(it.getApks()).thenReturn(listOf(apkInfo))
        }
    }

    private fun readyStateManager(device: IDevice): DeployStateManager {
        return Mockito.mock(DeployStateManager::class.java).also {
            Mockito.`when`(it.updateDeployState()).thenReturn(JuggDeployState.READY)
            Mockito.`when`(it.updateDeployState(device)).thenReturn(JuggDeployState.READY)
            Mockito.`when`(it.getDeployState(device)).thenReturn(JuggDeployState.READY)
        }
    }

    private fun hotReloadDeployData(apkInfo: ApkInfo, className: String): JuggDeployData {
        val deployItem = DeployItem(
            name = className,
            type = CompileOutput.Type.Dex,
            checksum = 1L,
            content = byteArrayOf(1),
            apkPath = apkInfo.files.first().apkFile.path,
            targetApkPaths = listOf(apkInfo.files.first().apkFile.path),
        )
        return JuggDeployData(
            apks = listOf(apkInfo),
            newClasses = emptyList(),
            hotFixModifiedClasses = emptyList(),
            hotReloadModifiedClasses = listOf(ClassDeployItem(deployItem, emptyList())),
            effectedClassNodes = emptyList(),
            overlays = emptyList(),
            parsedDex = ParsedDex.EMPTY,
            isFullRes = false,
            isWarmUp = false,
        )
    }

    private fun createHelper(
        deployTargetManager: IDeployTargetManager = Mockito.mock(IDeployTargetManager::class.java),
        deployStateManager: DeployStateManager = Mockito.mock(DeployStateManager::class.java),
        deployFileManager: DeployFileManager = Mockito.mock(DeployFileManager::class.java),
        dependencyChangeManager: IDependencyChangeManager = Mockito.mock(IDependencyChangeManager::class.java),
        deployHistoryManager: IDeployHistoryManager = Mockito.mock(IDeployHistoryManager::class.java),
        juggRunningTaskStatusManager: IJuggRunningTaskStatusManager = JuggRunningTaskStatusManager(),
        deployRetryHandler: DeployRetryHandler? = null,
        deployStateRecover: DeployStateRecover? = null,
        deployRunTaskExecutor: IJuggDeployRunTaskExecutor? = null,
        libraryTestApkBackfillHelper: LibraryTestApkBackfillHelper? = null,
        environment: IDeployHost = TestDeployEnvironment(),
        logger: Logger = TestGlobal.getLogger(),
        compileContext: ICompileContext? = null,
    ): JuggDeployerHelper {
        val project = Mockito.mock(Project::class.java)
        Mockito.`when`(project.basePath).thenReturn("/tmp/jugg-deploy-test")

        val finalCompileContext = compileContext ?: Mockito.mock(ICompileContext::class.java).also {
            Mockito.`when`(it.isDebuggable).thenReturn(true)
        }
        val compileContextManager = Mockito.mock(CompileContextManager::class.java)
        Mockito.`when`(compileContextManager.compileContext).thenReturn(finalCompileContext)

        val passthroughBackfillHelper = libraryTestApkBackfillHelper
            ?: Mockito.mock(LibraryTestApkBackfillHelper::class.java).also {
                Mockito.`when`(
                    it.backfillIfNeeded(
                        spec = anyOrNull(),
                        data = any(),
                        uiHandler = any(),
                        installBackfilledApks = any(),
                    )
                ).thenAnswer { invocation -> invocation.getArgument<JuggDeployData>(1) }
            }

        return JuggDeployerHelper(
            deployTargetManager = deployTargetManager,
            deployFileManager = deployFileManager,
            deployHistoryManager = deployHistoryManager,
            deployStateManager = deployStateManager,
            dependencyChangeManager = dependencyChangeManager,
            juggRunningTaskStatusManager = juggRunningTaskStatusManager,
            compileContextManager = compileContextManager,
            juggServer = Mockito.mock(JuggServer::class.java),
            taskRunnerManager = Mockito.mock(TaskRunnerManager::class.java),
            deploymentService = Mockito.mock(IJuggDeployerDeploymentService::class.java),
            environment = environment,
            logger = logger,
            stateRecover = deployStateRecover,
            retryHandler = deployRetryHandler,
            deployRunTaskExecutor = deployRunTaskExecutor,
            libraryTestApkBackfillHelper = passthroughBackfillHelper,
        )
    }

    companion object {
        @BeforeClass
        @JvmStatic
        fun initTestEnv() {
            TestGlobal.init()
            JuggSettings.isEmbeddedToApk = false
        }
    }
}
