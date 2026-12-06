package com.sickworm.intellij.jugg.deploy.hotreload

import com.sickworm.intellij.jugg.deploy.api.IDevice
import com.sickworm.intellij.jugg.deploy.api.Deploy
import com.sickworm.intellij.jugg.deploy.api.DexComparator
import com.sickworm.intellij.jugg.deploy.api.ApkEntry
import com.sickworm.intellij.jugg.deploy.api.ByteString
import com.intellij.openapi.diagnostic.Logger
import com.sickworm.intellij.jugg.compiler.CompileOutput
import com.sickworm.intellij.jugg.compiler.CompileUiHandler
import com.sickworm.intellij.jugg.compiler.ClassNode
import com.sickworm.intellij.jugg.deploy.DirectHotReloadClass
import com.sickworm.intellij.jugg.deploy.DirectHotReloadResult
import com.sickworm.intellij.jugg.deploy.DirectHotReloadWriter
import com.sickworm.intellij.jugg.deploy.JuggJvmtiAgentManager
import com.sickworm.intellij.jugg.deploy.direct.DirectOverlayStateCheckResult
import com.sickworm.intellij.jugg.deploy.direct.DirectOverlayStateChecker
import com.sickworm.intellij.jugg.deploy.direct.DirectOverlayWriteRequest
import com.sickworm.intellij.jugg.deploy.direct.DirectOverlayWriteResult
import com.sickworm.intellij.jugg.deploy.direct.DirectOverlayWriter
import com.sickworm.intellij.jugg.deploy.IDeviceAdb
import com.sickworm.intellij.jugg.deploy.direct.DirectOverlayDeployFailedException
import com.sickworm.intellij.jugg.deploy.direct.DirectOverlayDirtyException
import com.sickworm.intellij.jugg.deploy.run.ClassDeployItem
import com.sickworm.intellij.jugg.deploy.run.DeployItem
import com.sickworm.intellij.jugg.deploy.run.IAsDeployerCompat
import com.sickworm.intellij.jugg.deploy.run.IApplyChangesExecutor
import com.sickworm.intellij.jugg.deploy.run.JuggDeployData
import com.sickworm.intellij.jugg.deploy.run.JuggInstallSession
import com.sickworm.intellij.jugg.deploy.run.LaunchContext
import com.sickworm.intellij.jugg.deploy.run.JuggDeploymentCacheEntry
import com.sickworm.intellij.jugg.deploy.run.JuggOverlayId
import com.sickworm.intellij.jugg.deploy.run.JuggOverlayUpdate
import com.sickworm.intellij.jugg.deploy.run.flow.DeployRetryHandler
import com.sickworm.intellij.jugg.jvmti_agent.BuildConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.Mockito
import org.mockito.kotlin.any
import org.mockito.kotlin.whenever
import java.io.File

class DirectAppSandboxDeployTransportTest {

    @Test
    fun `run-as compatible app should keep Android Studio deploy path`() {
        val result = transport(CompatibleAdb()).tryDeploy(
            packageName = "com.example.app",
            data = classData(),
            overlayUpdate = null,
            applyChangesExecutor = Mockito.mock(IApplyChangesExecutor::class.java),
            pids = emptyList(),
            appArch = Deploy.Arch.ARCH_64_BIT,
        )

        assertNull(result)
    }

    @Test
    fun `resource-only deploy refreshes resources without process restart`() {
        assertDirectDeploy(resourceData(), needsRestart = false, expectedRefreshResources = true)
    }

    @Test
    fun `method and resource changes apply together without process restart`() {
        assertDirectDeploy(
            classData().copy(overlays = resourceData().overlays),
            needsRestart = false,
            expectedRefreshResources = true,
        )
    }

    @Test
    fun `pure method changes remain online after overlay commit`() {
        assertDirectDeploy(classData(), needsRestart = false)
    }

    @Test
    fun `resolved 32 bit ABI is forwarded to startup agent preparation`() {
        assertDirectDeploy(classData(), needsRestart = false, appArch = Deploy.Arch.ARCH_32_BIT)
    }

    @Test
    fun `new classes remain online after overlay commit`() {
        assertDirectDeploy(newClassData(), needsRestart = false)
    }

    @Test
    fun `empty payload completes Direct Apply Changes without restart`() {
        assertDirectDeploy(
            JuggDeployData.forDryDeploy(emptyList()).copy(isPushOverlayOnly = false),
            needsRestart = false,
        )
    }

    @Test
    fun `missing modified class explains why committed overlay needs restart`() {
        val logger = Mockito.mock(Logger::class.java)

        listOf("CLASS_NOT_FOUND", "MISSING").forEach { result ->
            assertDirectDeploy(
                classData(),
                needsRestart = true,
                hotReloadResult = DirectHotReloadResult(false, "$result\tLcom/example/Foo;"),
                logger = logger,
            )
        }

        Mockito.verify(logger, Mockito.times(2)).info(
            "Direct app sandbox could not redefine com.example.Foo because it is not loaded in the running " +
                "process; restarting the app to activate the committed class overlay.",
        )
    }

    @Test
    fun `new class definition failure explains why committed overlay needs restart`() {
        val logger = Mockito.mock(Logger::class.java)

        assertDirectDeploy(
            newClassData(),
            needsRestart = true,
            hotReloadResult = DirectHotReloadResult(
                false,
                "ERROR\tdefine_new_classes\t0\tdefining new classes failed: " +
                    "java.lang.NoSuchFieldException: mLoadedApk",
            ),
            logger = logger,
        )

        Mockito.verify(logger).info(
            "Direct app sandbox could not add new classes to the running process; restarting the app to activate " +
                "the committed class overlay. Cause: java.lang.NoSuchFieldException: mLoadedApk",
        )
    }

    @Test
    fun `Activity relaunch failure falls back to process restart`() {
        assertDirectDeploy(
            classData(),
            needsRestart = true,
            hotReloadResult = DirectHotReloadResult(false, "ERROR\trestart_activity\t0\tActivity relaunch failed"),
        )
    }

    @Test
    fun `full resource replay preserves full push semantics and refreshes resources`() {
        assertDirectDeploy(
            resourceData().copy(isFullRes = true),
            needsRestart = false,
            expectedRefreshResources = true,
        )
    }

    @Test
    fun `resource refresh failure falls back to process restart`() {
        assertDirectDeploy(
            resourceData(),
            needsRestart = true,
            hotReloadResult = DirectHotReloadResult(false, "ERROR\trefresh_resources\t0\tRefresh failed"),
            expectedRefreshResources = true,
        )
    }

    @Test
    fun `overlay-only class replay must restart even when methods are redefinable`() {
        assertDirectDeploy(
            classData().copy(isPushOverlayOnly = true),
            needsRestart = true,
            expectRuntimeApply = false,
        )
    }

    @Test
    fun `reinstall replay and compat class payloads must restart`() {
        assertDirectDeploy(
            classData().copy(isRecoverReplayAfterReinstall = true),
            needsRestart = true,
            expectRuntimeApply = false,
        )
        assertDirectDeploy(
            classData().copy(isCompatDeploy = true),
            needsRestart = true,
            expectRuntimeApply = false,
        )
    }

    @Test
    fun `APK updates must not be treated as pure method reload`() {
        assertDirectDeploy(classData().copy(updateApkFiles = listOf(
            DeployItem("AndroidManifest.xml", CompileOutput.Type.Res, 1, byteArrayOf(8), "base.apk"),
            DeployItem("lib/arm64-v8a/libdemo.so", CompileOutput.Type.NativeLib, 2, byteArrayOf(9), "base.apk"),
        )), needsRestart = true, expectRuntimeApply = false)
    }

    @Test
    fun `unavailable app sandbox asks for one compat redeploy instead of recovering`() {
        val error = captureAnyFailure {
            transport(UnavailableAdb()).tryDeploy(
                packageName = "com.example.app",
                data = classData(),
                overlayUpdate = overlayUpdate(classData()),
                applyChangesExecutor = Mockito.mock(IApplyChangesExecutor::class.java),
                pids = emptyList(),
                appArch = Deploy.Arch.ARCH_64_BIT,
            )
        }

        assertEquals(DeployRetryHandler.REDEPLOY_WITH_COMPAT_MESSAGE, error.message)
    }

    @Test
    fun `compat payload is staged for the app to import without preparing any agent`() {
        val adb = UnavailableAdb()
        val data = compatData()
        val compat = Mockito.mock(IApplyChangesExecutor::class.java)
        whenever(compat.buildOverlayId(any(), any())).thenReturn(JuggOverlayId(Any(), "next", false))
        var constructedAgents = 0
        var constructedHotReloadWriters = 0

        Mockito.mockConstruction(JuggJvmtiAgentManager::class.java) { _, _ ->
            constructedAgents++
        }.use {
            Mockito.mockConstruction(DirectHotReloadWriter::class.java) { _, _ ->
                constructedHotReloadWriters++
            }.use {
                val result = requireNotNull(
                    transport(adb).tryDeploy(
                        packageName = "com.example.app",
                        data = data,
                        overlayUpdate = overlayUpdate(data),
                        applyChangesExecutor = compat,
                        pids = listOf(123),
                        appArch = Deploy.Arch.ARCH_64_BIT,
                    ),
                )

                val pending = requireNotNull(result.pendingRequest)
                assertTrue(result.needsRestart)
                assertEquals("com.example.app", pending.packageName)
                assertEquals("next", result.overlayId.sha)
                assertEquals(0, constructedAgents)
                assertEquals(0, constructedHotReloadWriters)
                assertEquals(
                    listOf("payload.zip", "request.properties", "ready"),
                    adb.pushedPaths.map { it.substringAfterLast('/') },
                )
                assertTrue(
                    adb.pushedPaths.toString(),
                    adb.pushedPaths.all {
                        it.startsWith(
                            "/sdcard/Android/data/com.example.app/files/jugg/rootless-compat/${pending.requestId}/",
                        )
                    },
                )
                val metadata = requireNotNull(adb.requestMetadata)
                assertTrue(metadata, metadata.contains("requestId=${pending.requestId}"))
                assertTrue(metadata, metadata.contains("nextOverlayId=next"))
            }
        }
    }

    @Test
    fun `run-as incompatible class payload should require Direct Deploy cache`() {
        val error = captureFailure {
            transport(DirectAdb()).tryDeploy(
                packageName = "com.example.app",
                data = classData(),
                overlayUpdate = null,
                applyChangesExecutor = Mockito.mock(IApplyChangesExecutor::class.java),
                pids = emptyList(),
                appArch = Deploy.Arch.ARCH_64_BIT,
            )
        }

        assertTrue(error.message.orEmpty().contains("existing deployment cache"))
    }

    private fun captureFailure(block: () -> Unit): DirectOverlayDeployFailedException {
        return try {
            block()
            throw AssertionError("Expected DirectOverlayDeployFailedException")
        } catch (e: DirectOverlayDeployFailedException) {
            e
        }
    }

    private fun captureAnyFailure(block: () -> Unit): Exception {
        return try {
            block()
            throw AssertionError("Expected the deploy to fail")
        } catch (e: Exception) {
            e
        }
    }

    private fun compatData(): JuggDeployData {
        return JuggDeployData.forDryDeploy(emptyList()).copy(
            overlays = listOf(
                DeployItem(
                    name = BuildConfig.ENABLE_COMPAT_DEPLOY_FLAG_FILE,
                    type = CompileOutput.Type.Asset,
                    checksum = 3,
                    content = byteArrayOf(3),
                    apkPath = DeployItem.FLAG_BASE_APK,
                ),
                DeployItem(
                    name = "resource.ap_",
                    type = CompileOutput.Type.Asset,
                    checksum = 4,
                    content = byteArrayOf(4, 5),
                    apkPath = DeployItem.FLAG_BASE_APK,
                ),
            ),
            isCompatDeploy = true,
            isFullRes = true,
        )
    }

    @Test
    fun `overlay writer FAILED_DIRTY and SKIPPED map to dirty and failed exceptions`() {
        val compat = Mockito.mock(IAsDeployerCompat::class.java)
        whenever(compat.buildOverlayId(any(), any())).thenReturn(JuggOverlayId(Any(), "next", false))
        val data = classData()
        val update = overlayUpdate(data)

        Mockito.mockConstruction(JuggJvmtiAgentManager::class.java) { manager, _ ->
            whenever(manager.pushAgentToApp(any(), any(), any())).thenReturn(true)
        }.use {
            Mockito.mockConstruction(DirectOverlayStateChecker::class.java) { checker, _ ->
                whenever(checker.checkDevice(any(), any())).thenReturn(DirectOverlayStateCheckResult.MATCHED)
            }.use {
                Mockito.mockConstruction(DirectOverlayWriter::class.java) { writer, _ ->
                    whenever(writer.write(any())).thenReturn(DirectOverlayWriteResult.FAILED_DIRTY)
                }.use {
                    try {
                        transport(DirectAdb()).tryDeploy("com.example.app", data, update, compat, listOf(123), Deploy.Arch.ARCH_64_BIT)
                        org.junit.Assert.fail("Expected DirectOverlayDirtyException")
                    } catch (expected: DirectOverlayDirtyException) {
                        assertTrue(expected.message!!.contains("after mutation"))
                    }
                }
                Mockito.mockConstruction(DirectOverlayWriter::class.java) { writer, _ ->
                    whenever(writer.write(any())).thenReturn(DirectOverlayWriteResult.SKIPPED)
                }.use {
                    try {
                        transport(DirectAdb()).tryDeploy("com.example.app", data, update, compat, listOf(123), Deploy.Arch.ARCH_64_BIT)
                        org.junit.Assert.fail("Expected DirectOverlayDeployFailedException")
                    } catch (expected: DirectOverlayDeployFailedException) {
                        assertTrue(expected.message!!.contains("before commit"))
                    }
                }
            }
        }
    }

    @Test
    fun `state check mismatch or unknown aborts before writer and base install passes empty expected id`() {
        val compat = Mockito.mock(IAsDeployerCompat::class.java)
        whenever(compat.buildOverlayId(any(), any())).thenReturn(JuggOverlayId(Any(), "next", false))
        val data = classData()
        val baseInstallUpdate = overlayUpdate(data, JuggOverlayId(Any(), "base-sha", isBaseInstall = true))

        listOf(DirectOverlayStateCheckResult.MISMATCHED, DirectOverlayStateCheckResult.UNKNOWN).forEach { stateResult ->
            var checkedId: String? = null
            Mockito.mockConstruction(JuggJvmtiAgentManager::class.java) { manager, _ ->
                whenever(manager.pushAgentToApp(any(), any(), any())).thenReturn(true)
            }.use {
                Mockito.mockConstruction(DirectOverlayStateChecker::class.java) { checker, _ ->
                    whenever(checker.checkDevice(any(), any())).thenAnswer {
                        checkedId = it.getArgument(1)
                        stateResult
                    }
                }.use {
                    Mockito.mockConstruction(DirectOverlayWriter::class.java).use { writers ->
                        try {
                            transport(DirectAdb()).tryDeploy(
                                "com.example.app", data, baseInstallUpdate, compat, listOf(123), Deploy.Arch.ARCH_64_BIT,
                            )
                            org.junit.Assert.fail("Expected DirectOverlayDeployFailedException for $stateResult")
                        } catch (expected: DirectOverlayDeployFailedException) {
                            assertTrue(expected.message!!.contains(stateResult.name))
                        }
                        assertEquals("", checkedId)
                        assertEquals(0, writers.constructed().size)
                    }
                }
            }
        }
    }

    @Test
    fun `prepareStartupAgent failure throws DirectOverlayDeployFailedException before state check`() {
        val compat = Mockito.mock(IAsDeployerCompat::class.java)
        val data = classData()
        val update = overlayUpdate(data)

        Mockito.mockConstruction(JuggJvmtiAgentManager::class.java) { manager, _ ->
            whenever(manager.pushAgentToApp(any(), any(), any())).thenReturn(false)
        }.use {
            try {
                transport(DirectAdb()).tryDeploy("com.example.app", data, update, compat, listOf(123), Deploy.Arch.ARCH_64_BIT)
                org.junit.Assert.fail("Expected DirectOverlayDeployFailedException when pushAgentToApp fails")
            } catch (expected: DirectOverlayDeployFailedException) {
                assertTrue(expected.message!!.contains("startup agent preparation failed"))
            }
        }

        val markerFailAdb = object : DirectAdb() {
            override fun execAdbShellScript(cmd: String): String {
                if (cmd.contains("direct_resource_overlay")) {
                    return "permission denied\n__JUGG_APP_SANDBOX_REPAIR_START__\n__JUGG_APP_SANDBOX_REPAIRED__"
                }
                return super.execAdbShellScript(cmd)
            }
        }
        Mockito.mockConstruction(JuggJvmtiAgentManager::class.java) { manager, _ ->
            whenever(manager.pushAgentToApp(any(), any(), any())).thenReturn(true)
        }.use {
            try {
                transport(markerFailAdb).tryDeploy("com.example.app", data, update, compat, listOf(123), Deploy.Arch.ARCH_64_BIT)
                org.junit.Assert.fail("Expected DirectOverlayDeployFailedException when resource flag touch fails")
            } catch (expected: DirectOverlayDeployFailedException) {
                assertTrue(expected.message!!.contains("resource loader preparation failed"))
            }
        }
    }

    @Test
    fun `devices below API 26 skip direct deploy and API 29 with resources forces restart`() {
        val compat = Mockito.mock(IAsDeployerCompat::class.java)
        whenever(compat.buildOverlayId(any(), any())).thenReturn(JuggOverlayId(Any(), "next", false))

        val api25Adb = object : DirectAdb() {
            override val api: Int = 25
        }
        assertNull(
            transport(api25Adb).tryDeploy("com.example.app", classData(), overlayUpdate(classData()), compat, listOf(123), Deploy.Arch.ARCH_64_BIT),
        )

        val api29Adb = object : DirectAdb() {
            override val api: Int = 29
        }
        val resData = resourceData()
        Mockito.mockConstruction(JuggJvmtiAgentManager::class.java) { manager, _ ->
            whenever(manager.pushAgentToApp(any(), any(), any())).thenReturn(true)
        }.use {
            Mockito.mockConstruction(DirectOverlayStateChecker::class.java) { checker, _ ->
                whenever(checker.checkDevice(any(), any())).thenReturn(DirectOverlayStateCheckResult.MATCHED)
            }.use {
                Mockito.mockConstruction(DirectOverlayWriter::class.java) { writer, _ ->
                    whenever(writer.write(any())).thenReturn(DirectOverlayWriteResult.SUCCESS)
                }.use {
                    Mockito.mockConstruction(DirectHotReloadWriter::class.java).use { reload ->
                        val result = requireNotNull(
                            transport(api29Adb).tryDeploy(
                                "com.example.app", resData, overlayUpdate(resData), compat, listOf(123), Deploy.Arch.ARCH_64_BIT,
                            ),
                        )
                        assertTrue(result.needsRestart)
                        assertEquals(0, reload.constructed().size)
                    }
                }
            }
        }
    }

    @Test
    fun `missing main process pid restarts on runtime changes and stays online on empty payload`() {
        val compat = Mockito.mock(IAsDeployerCompat::class.java)
        whenever(compat.buildOverlayId(any(), any())).thenReturn(JuggOverlayId(Any(), "next", false))
        val noPidAdb = object : DirectAdb() {
            override fun execAdbShellCmd(cmd: String): String {
                return if (cmd.startsWith("pidof ")) "" else super.execAdbShellCmd(cmd)
            }
        }

        Mockito.mockConstruction(JuggJvmtiAgentManager::class.java) { manager, _ ->
            whenever(manager.pushAgentToApp(any(), any(), any())).thenReturn(true)
        }.use {
            Mockito.mockConstruction(DirectOverlayStateChecker::class.java) { checker, _ ->
                whenever(checker.checkDevice(any(), any())).thenReturn(DirectOverlayStateCheckResult.MATCHED)
            }.use {
                Mockito.mockConstruction(DirectOverlayWriter::class.java) { writer, _ ->
                    whenever(writer.write(any())).thenReturn(DirectOverlayWriteResult.SUCCESS)
                }.use {
                    val emptyData = JuggDeployData.forDryDeploy(emptyList()).copy(isPushOverlayOnly = false)
                    val emptyResult = requireNotNull(
                        transport(noPidAdb).tryDeploy("com.example.app", emptyData, overlayUpdate(emptyData), compat, emptyList(), Deploy.Arch.ARCH_64_BIT),
                    )
                    assertEquals(false, emptyResult.needsRestart)

                    val changeData = classData()
                    val changeResult = requireNotNull(
                        transport(noPidAdb).tryDeploy("com.example.app", changeData, overlayUpdate(changeData), compat, emptyList(), Deploy.Arch.ARCH_64_BIT),
                    )
                    assertTrue(changeResult.needsRestart)

                    // pidof returns 123, which does not match knownPids [999] -> treated as not running.
                    val unmatchedPidResult = requireNotNull(
                        transport(DirectAdb()).tryDeploy("com.example.app", changeData, overlayUpdate(changeData), compat, listOf(999), Deploy.Arch.ARCH_64_BIT),
                    )
                    assertTrue(unmatchedPidResult.needsRestart)
                }
            }
        }
    }

    @Test
    fun `multi-class modified dex and restart-only payload types bypass DirectHotReloadWriter`() {
        val multiClassDexData = JuggDeployData.forDryDeploy(emptyList()).copy(
            hotReloadModifiedClasses = listOf(
                ClassDeployItem(
                    DeployItem("com.example.Multi", CompileOutput.Type.Dex, 1, byteArrayOf(1), DeployItem.FLAG_CLASS),
                    listOf(
                        ClassNode("Multi.dex", "Lcom/example/A;", 1, emptyList(), emptyList(), emptyList(), "Ljava/lang/Object;", "A.java"),
                        ClassNode("Multi.dex", "Lcom/example/B;", 1, emptyList(), emptyList(), emptyList(), "Ljava/lang/Object;", "B.java"),
                    ),
                ),
            ),
            isPushOverlayOnly = false,
        )
        assertDirectDeploy(multiClassDexData, needsRestart = true, expectRuntimeApply = false)

        val nativeLibData = JuggDeployData.forDryDeploy(emptyList()).copy(
            nativeLibraryOverlays = listOf(DeployItem("lib/arm64-v8a/libfoo.so", CompileOutput.Type.NativeLib, 1, byteArrayOf(1), "base.apk")),
            isPushOverlayOnly = false,
        )
        assertDirectDeploy(nativeLibData, needsRestart = true, expectRuntimeApply = false)

        val hotFixClassData = JuggDeployData.forDryDeploy(emptyList()).copy(
            hotFixModifiedClasses = classData().hotReloadModifiedClasses,
            isPushOverlayOnly = false,
        )
        assertDirectDeploy(hotFixClassData, needsRestart = true, expectRuntimeApply = false)

        val apkRootOverlayData = JuggDeployData.forDryDeploy(emptyList()).copy(
            overlays = listOf(DeployItem("META-INF/custom.properties", CompileOutput.Type.Asset, 1, byteArrayOf(1), "base.apk")),
            isPushOverlayOnly = false,
        )
        assertDirectDeploy(apkRootOverlayData, needsRestart = true, expectRuntimeApply = false)

        val composeResData = resourceData().copy(isComposeResourceCompiled = true)
        assertDirectDeploy(composeResData, needsRestart = true, expectRuntimeApply = false)
    }

    private fun overlayUpdate(
        data: JuggDeployData,
        baseId: JuggOverlayId = JuggOverlayId(Any(), "base", false),
    ): JuggOverlayUpdate {
        return JuggOverlayUpdate(
            JuggDeploymentCacheEntry(Any(), emptyList(), baseId),
            DexComparator.ChangedClasses(
                (data.newClasses + data.hotFixModifiedClasses).map { it.toIncompleteDexClass() },
                data.hotReloadModifiedClasses.map { it.toIncompleteDexClass() },
            ),
            data.overlays.associate { item ->
                val entry = Mockito.mock(ApkEntry::class.java)
                whenever(entry.qualifiedPath).thenReturn("base.apk/${item.name}")
                entry to ByteString.copyFrom(item.content)
            },
            Any(),
        )
    }

    private fun resourceData() = JuggDeployData.forDryDeploy(emptyList()).copy(
        overlays = listOf(DeployItem("resources.arsc", CompileOutput.Type.Res, 1, byteArrayOf(7), "base.apk")),
        isPushOverlayOnly = false,
    )

    private fun assertDirectDeploy(
        data: JuggDeployData,
        needsRestart: Boolean,
        hotReloadResult: DirectHotReloadResult = DirectHotReloadResult(true, "OK"),
        expectedRefreshResources: Boolean = false,
        expectRuntimeApply: Boolean = true,
        logger: Logger = Mockito.mock(Logger::class.java),
        appArch: Deploy.Arch = Deploy.Arch.ARCH_64_BIT,
    ) {
        val compat = Mockito.mock(IAsDeployerCompat::class.java)
        val baseId = JuggOverlayId(Any(), "base", false)
        val nextId = JuggOverlayId(Any(), "next", false)
        whenever(compat.buildOverlayId(any(), any())).thenReturn(nextId)
        val overlayUpdate = overlayUpdate(data, baseId)
        var written: DirectOverlayWriteRequest? = null
        var checkedExpectedOverlayId: String? = null
        var pushedAppArch: String? = null
        Mockito.mockConstruction(JuggJvmtiAgentManager::class.java) { manager, _ ->
            whenever(manager.pushAgentToApp(any(), any(), any())).thenAnswer {
                pushedAppArch = it.getArgument(2)
                true
            }
        }.use { _ ->
            Mockito.mockConstruction(DirectOverlayStateChecker::class.java) { checker, _ ->
                whenever(checker.checkDevice(any(), any())).thenAnswer {
                    checkedExpectedOverlayId = it.getArgument(1)
                    DirectOverlayStateCheckResult.MATCHED
                }
            }.use { _ ->
                Mockito.mockConstruction(DirectOverlayWriter::class.java) { writer, _ ->
                    whenever(writer.write(any())).thenAnswer {
                        written = it.getArgument(0)
                        DirectOverlayWriteResult.SUCCESS
                    }
                }.use { _ ->
                    assertDirectResult(
                        data, overlayUpdate, compat, needsRestart, hotReloadResult,
                        expectedRefreshResources,
                        expectRuntimeApply,
                        logger,
                        appArch,
                    )
                }
            }
        }
        assertEquals("base", checkedExpectedOverlayId)
        assertEquals(appArch.name, pushedAppArch)
        assertEquals(data.isFullRes, requireNotNull(written).isFullResourcePush)
        val expectedPaths = (overlayUpdate.dexOverlays.newClasses + overlayUpdate.dexOverlays.modifiedClasses)
            .map { "${it.name}.dex" } + data.overlays.map { "base.apk/${it.name}" }
        assertEquals(expectedPaths, written!!.files.map { it.path })
    }

    private fun assertDirectResult(
        data: JuggDeployData,
        overlayUpdate: JuggOverlayUpdate,
        compat: IAsDeployerCompat,
        needsRestart: Boolean,
        hotReloadResult: DirectHotReloadResult,
        expectedRefreshResources: Boolean,
        expectRuntimeApply: Boolean,
        logger: Logger,
        appArch: Deploy.Arch,
    ) {
        var restartActivity: Boolean? = null
        var refreshResources: Boolean? = null
        var newClassCount: Int? = null
        var modifiedClassCount: Int? = null
        Mockito.mockConstruction(DirectHotReloadWriter::class.java) { writer, _ ->
            whenever(writer.apply(any(), any(), any(), any(), any(), any())).thenAnswer {
                newClassCount = it.getArgument<List<DirectHotReloadClass>>(2).size
                modifiedClassCount = it.getArgument<List<DirectHotReloadClass>>(3).size
                refreshResources = it.getArgument(4)
                restartActivity = it.getArgument(5)
                hotReloadResult
            }
        }.use { reload ->
            val deploy = {
                requireNotNull(transport(DirectAdb(), logger).tryDeploy(
                    "com.example.app", data, overlayUpdate, compat, listOf(123), appArch,
                ))
            }
            val result = deploy()
            assertEquals("next", result.overlayId.sha)
            assertEquals(needsRestart, result.needsRestart)
            assertEquals(if (expectRuntimeApply) 1 else 0, reload.constructed().size)
            if (expectRuntimeApply) {
                assertEquals(data.newClasses.size, newClassCount)
                assertEquals(data.hotReloadModifiedClasses.size, modifiedClassCount)
                assertEquals(expectedRefreshResources, refreshResources)
                assertEquals(data.isNeedRestartActivity, restartActivity)
            }
        }
    }

    private fun transport(
        adb: IDeviceAdb,
        logger: Logger = Mockito.mock(Logger::class.java),
    ): DirectAppSandboxDeployTransport {
        val context = LaunchContext(
            device = Mockito.mock(IDevice::class.java),
            deviceAdb = adb,
            installersRoot = "",
            installSession = Mockito.mock(JuggInstallSession::class.java),
            deployDebugger = com.sickworm.intellij.jugg.deploy.run.NoDeployDebugger,
            deviceAbi = "arm64-v8a",
            exceptOverlayIds = emptyMap(),
            isSkipExceptOverlayCheck = false,
            compileUiHandler = Mockito.mock(CompileUiHandler::class.java),
            isDirectOverlaySettingsEnabled = false,
            isDeviceReadyDeploy = true,
            isAllowDirectOverlayDeploy = false,
        )
        return DirectAppSandboxDeployTransport(context, logger)
    }

    private fun classData(): JuggDeployData {
        return JuggDeployData.forDryDeploy(emptyList()).copy(
            hotReloadModifiedClasses = listOf(
                ClassDeployItem(
                    DeployItem(
                        "com.example.Foo",
                        CompileOutput.Type.Dex,
                        1,
                        byteArrayOf(1),
                        DeployItem.FLAG_CLASS,
                    ),
                    listOf(ClassNode("Foo.dex", "Lcom/example/Foo;", 1, emptyList(), emptyList(),
                        emptyList(), "Ljava/lang/Object;", "Foo.java")),
                ),
            ),
            isPushOverlayOnly = false,
        )
    }

    private fun newClassData(): JuggDeployData {
        return JuggDeployData.forDryDeploy(emptyList()).copy(
            newClasses = listOf(
                ClassDeployItem(
                    DeployItem(
                        "com.example.NewClass",
                        CompileOutput.Type.Dex,
                        1,
                        byteArrayOf(1),
                        DeployItem.FLAG_CLASS,
                    ),
                    listOf(ClassNode("NewClass.dex", "Lcom/example/NewClass;", 1, emptyList(), emptyList(),
                        emptyList(), "Ljava/lang/Object;", "NewClass.java")),
                ),
            ),
            isPushOverlayOnly = false,
        )
    }

    private open class CompatibleAdb : IDeviceAdb {
        override val displayName: String = "fake"
        override val api: Int = 35
        override val serial: String = "serial"
        override val isOnline: Boolean = true

        override fun execAdbShellCmd(cmd: String): String = ""

        override fun execAdbShellScript(cmd: String): String {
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

    /**
     * Production user ROM capability model: `run-as` fails, the shell UID is out of the Apply
     * Changes range, adbd cannot run as root and no non-interactive `su` exists.
     */
    private class UnavailableAdb : CompatibleAdb() {
        val pushedPaths = mutableListOf<String>()
        var requestMetadata: String? = null

        override fun execAdbShellCmd(cmd: String): String {
            return when {
                cmd.startsWith("dumpsys package ") -> "dataDir=/data/user/0/com.example.app"
                cmd.startsWith("id -u") -> "2000"
                cmd.startsWith("id -Z") -> "u:r:shell:s0"
                else -> ""
            }
        }

        override fun execAdbShellScript(cmd: String): String = ""

        override fun push(from: File, to: String): Boolean {
            pushedPaths += to
            if (to.endsWith("request.properties")) {
                requestMetadata = from.readText()
            }
            return true
        }
    }

    private open class DirectAdb : CompatibleAdb() {
        override fun execAdbShellCmd(cmd: String): String {
            return when {
                cmd.startsWith("pidof ") -> "123"
                cmd.startsWith("dumpsys package ") -> "dataDir=/data/user/0/com.example.app"
                else -> ""
            }
        }

        override fun execAdbShellScript(cmd: String): String {
            return when {
                cmd.contains("__JUGG_RUN_AS_OK__") ->
                    "__JUGG_RUN_AS_OK__:1000\n__JUGG_RUN_AS_CONTEXT__:ctx|ctx"
                cmd.contains("__JUGG_DIRECT_SANDBOX_OK__") -> "__JUGG_DIRECT_SANDBOX_OK__"
                cmd.contains("direct_resource_overlay") ->
                    "success\n__JUGG_APP_SANDBOX_REPAIR_START__\n__JUGG_APP_SANDBOX_REPAIRED__"
                else -> ""
            }
        }
    }
}
