package com.sickworm.intellij.jugg.compiler

import com.intellij.openapi.diagnostic.Logger
import com.sickworm.intellij.jugg.JuggException
import com.sickworm.intellij.jugg.apk.ApkFileModifier
import com.sickworm.intellij.jugg.apk.ApkFileUnit
import com.sickworm.intellij.jugg.apk.ApkInfo
import com.sickworm.intellij.jugg.deploy.run.DeployItem
import com.sickworm.intellij.jugg.mock.TestGlobal
import com.sickworm.intellij.jugg.project.info.SigningConfig
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mockito.Mockito.mockConstruction
import org.mockito.kotlin.any
import org.mockito.kotlin.doThrow
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import java.io.File
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** L1/L2 regressions for APK routing, signing validation, and atomic incremental APK export. */
class IncrementalDeployHelperTest {

    @get:Rule
    val folder = TemporaryFolder()

    private val logger = mock<Logger>()

    @Test
    fun `updateApk throws baseApkNotFound when no base APK is present`() {
        val context = createContext(emptyList())
        val helper = IncrementalDeployHelper(context, logger)

        val error = assertFailsWith<JuggException> {
            helper.updateApk(emptyList(), emptyList(), skipSign = true)
        }
        assertTrue(error.message.orEmpty().contains("APK", ignoreCase = true))
    }

    @Test
    fun `updateApk rejects missing signing config, missing keystore, nonexistent keystore, and missing password`() {
        val baseApk = createMinimalApk("base.apk")
        val apkInfo = ApkInfo(baseApk, "com.example.app")
        val existingKeystore = folder.newFile("debug.keystore").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val missingKeystore = File(folder.root, "missing.keystore")

        val cases = listOf(
            null to "signing config not found",
            signingConfig(keystore = null, storePassword = "pw") to "keystore path is missing",
            signingConfig(keystore = missingKeystore, storePassword = "pw") to "keystore does not exist",
            signingConfig(keystore = existingKeystore, storePassword = null) to "keystore password is missing",
        )

        cases.forEach { (signingConfig, expectedReason) ->
            val context = createContext(listOf(apkInfo), signingConfig = signingConfig)
            val (isSuccess, failedReason) = IncrementalDeployHelper(context, logger).updateApk(
                apkInfos = listOf(apkInfo),
                allDeployItems = emptyList(),
                skipSign = false,
            )
            assertFalse(isSuccess, "Expected failure for $expectedReason")
            assertTrue(
                failedReason.contains(expectedReason, ignoreCase = true),
                "Expected '$expectedReason' in '$failedReason'",
            )
        }
    }

    @Test
    fun `updateApk bypasses default keystore validation when custom sign script is configured`() {
        val baseApk = createMinimalApk("base.apk")
        val apkInfo = ApkInfo(baseApk, "com.example.app")
        val context = createContext(listOf(apkInfo), signingConfig = null)
        var insertAndResignCalled = false

        mockConstruction(ApkFileModifier::class.java) { modifier, _ ->
            whenever(modifier.insertAndResign(false)).thenAnswer {
                insertAndResignCalled = true
                Unit
            }
        }.use {
            val (isSuccess, failedReason) = IncrementalDeployHelper(context, logger).updateApk(
                apkInfos = listOf(apkInfo),
                allDeployItems = emptyList(),
                customApkSignScript = "echo sign",
                skipSign = false,
            )
            assertTrue(isSuccess, "Unexpected failure: $failedReason")
            assertEquals("", failedReason)
            assertTrue(insertAndResignCalled)
        }
    }

    @Test
    fun `updateApk routes APK-scoped items to target APKs, broadcasts FLAG_BASE_APK, and separates Dex vs non-Dex paths`() {
        val baseApk = createMinimalApk("base.apk")
        val testApk = createMinimalApk("test.apk")
        val baseInfo = ApkInfo(baseApk, "com.example.app")
        val testInfo = ApkInfo(
            listOf(ApkFileUnit("com.example.app.test", "app.androidTest", true, testApk)),
            applicationId = "com.example.app.test",
            instrumentationTargetPackage = "com.example.app",
            instrumentationRunner = "androidx.test.runner.AndroidJUnitRunner",
        )
        val context = createContext(listOf(baseInfo, testInfo), signingConfig = null)

        val nativeBytes = "native-bytes".toByteArray()
        val nativeCrc = CRC32().apply { update(nativeBytes) }.value

        val sharedDex = DeployItem(
            name = "com/example/SharedClass",
            type = CompileOutput.Type.Dex,
            checksum = 1L,
            content = "dex0".toByteArray(),
            apkPath = DeployItem.FLAG_BASE_APK,
        )
        val baseOnlyDex = DeployItem(
            name = "com/example/AppClass",
            type = CompileOutput.Type.Dex,
            checksum = 11L,
            content = "dex1".toByteArray(),
            apkPath = baseApk.path,
        )
        val baseAsset = DeployItem(
            name = "assets/hello.txt",
            type = CompileOutput.Type.Asset,
            checksum = 2L,
            content = "hello".toByteArray(),
            apkPath = baseApk.path,
        )
        val baseNative = DeployItem(
            name = "lib/arm64-v8a/libsample.so",
            type = CompileOutput.Type.NativeLib,
            checksum = nativeCrc,
            content = nativeBytes,
            apkPath = baseApk.path,
        )
        val testDex = DeployItem(
            name = "com/example/AppTest",
            type = CompileOutput.Type.Dex,
            checksum = 3L,
            content = "dex2".toByteArray(),
            apkPath = testApk.path,
        )

        val (isSuccess, failedReason) = IncrementalDeployHelper(context, logger).updateApk(
            apkInfos = listOf(baseInfo, testInfo),
            allDeployItems = listOf(sharedDex, baseOnlyDex, baseAsset, baseNative, testDex),
            skipSign = true,
        )

        assertTrue(isSuccess, "Unexpected failure: $failedReason")
        ZipFile(baseApk).use { zip ->
            assertEquals("dex0", readEntry(zip, "${IncrementalDeployHelper.INCREMENTAL_DATA_PATH}com/example/SharedClass.dex"))
            assertEquals("dex1", readEntry(zip, "${IncrementalDeployHelper.INCREMENTAL_DATA_PATH}com/example/AppClass.dex"))
            assertEquals("hello", readEntry(zip, "assets/hello.txt"))
            assertEquals("native-bytes", readEntry(zip, "lib/arm64-v8a/libsample.so"))
            assertNull(zip.getEntry("${IncrementalDeployHelper.INCREMENTAL_DATA_PATH}com/example/AppTest.dex"))
        }
        ZipFile(testApk).use { zip ->
            assertEquals("dex0", readEntry(zip, "${IncrementalDeployHelper.INCREMENTAL_DATA_PATH}com/example/SharedClass.dex"))
            assertEquals("dex2", readEntry(zip, "${IncrementalDeployHelper.INCREMENTAL_DATA_PATH}com/example/AppTest.dex"))
            assertNull(zip.getEntry("${IncrementalDeployHelper.INCREMENTAL_DATA_PATH}com/example/AppClass.dex"))
            assertNull(zip.getEntry("assets/hello.txt"))
        }
    }

    @Test
    fun `exportIncrementalApk writes temp copy, remaps file paths while preserving sentinels, and atomically publishes`() {
        val baseApk = createMinimalApk("app-debug.apk")
        val outputDir = folder.newFolder("export_out")
        val keystore = folder.newFile("export.keystore").apply { writeBytes(byteArrayOf(1)) }
        val signingConfig = signingConfig(keystore = keystore, storePassword = "pw")
        val apkInfo = ApkInfo(baseApk, "com.example.app")
        val context = createContext(listOf(apkInfo), signingConfig = signingConfig)

        val addedPaths = mutableListOf<String>()
        val modifiedApkFiles = mutableListOf<File>()

        mockConstruction(ApkFileModifier::class.java) { modifier, mockContext ->
            val apkArg = mockContext.arguments()[0] as File
            modifiedApkFiles.add(apkArg)
            whenever(modifier.addFile(any(), any<ByteArray>())).thenAnswer { invocation ->
                addedPaths.add(invocation.getArgument(0))
                modifier
            }
            whenever(modifier.insertAndResign(false)).thenAnswer { Unit }
        }.use {
            val deployItems = listOf(
                DeployItem("com/example/BaseFlag", CompileOutput.Type.Dex, 1L, "abc".toByteArray(), DeployItem.FLAG_BASE_APK),
                DeployItem("assets/config.json", CompileOutput.Type.Asset, 2L, "{}".toByteArray(), baseApk.path),
            )
            val result = IncrementalDeployHelper(context, logger).exportIncrementalApk(outputDir, deployItems)

            assertTrue(result.isSuccess, "Expected export success, got: ${result.failedReason}")
            val expectedFinal = File(outputDir, "jugg_inc_app-debug.apk")
            assertEquals(listOf(expectedFinal), result.apkFiles)
            assertTrue(expectedFinal.isFile)
            assertFalse(File(outputDir, ".tmp_jugg_inc_app-debug.apk").exists())
            assertEquals(listOf(File(outputDir, ".tmp_jugg_inc_app-debug.apk")), modifiedApkFiles)
            assertEquals(
                listOf("${IncrementalDeployHelper.INCREMENTAL_DATA_PATH}com/example/BaseFlag.dex", "assets/config.json"),
                addedPaths,
            )
        }
    }

    @Test
    fun `exportIncrementalApk returns failure without publishing final APK when signing fails`() {
        val baseApk = createMinimalApk("app-debug.apk")
        val outputDir = folder.newFolder("export_fail")
        val keystore = folder.newFile("export-fail.keystore").apply { writeBytes(byteArrayOf(1)) }
        val signingConfig = signingConfig(keystore = keystore, storePassword = "pw")
        val apkInfo = ApkInfo(baseApk, "com.example.app")
        val context = createContext(listOf(apkInfo), signingConfig = signingConfig)

        mockConstruction(ApkFileModifier::class.java) { modifier, _ ->
            doThrow(IllegalStateException("apksigner failed")).whenever(modifier).insertAndResign(false)
        }.use {
            val result = IncrementalDeployHelper(context, logger).exportIncrementalApk(outputDir, emptyList())

            assertFalse(result.isSuccess)
            assertTrue(result.apkFiles.isEmpty())
            assertTrue(result.failedReason.orEmpty().contains("apksigner failed"))
            assertFalse(File(outputDir, "jugg_inc_app-debug.apk").exists())
            assertFalse(File(outputDir, ".tmp_jugg_inc_app-debug.apk").exists())
        }
    }

    @Test
    fun `exportIncrementalApk forwards customApkSignScript without requiring default keystore`() {
        val baseApk = createMinimalApk("app-debug.apk")
        val outputDir = folder.newFolder("export_custom_sign")
        val apkInfo = ApkInfo(baseApk, "com.example.app")
        val context = createContext(listOf(apkInfo), signingConfig = null)
        var signRunnerPresent = false

        mockConstruction(ApkFileModifier::class.java) { modifier, mockContext ->
            signRunnerPresent = mockContext.arguments()[5] != null
            whenever(modifier.insertAndResign(false)).thenAnswer { Unit }
        }.use {
            val result = IncrementalDeployHelper(context, logger).exportIncrementalApk(
                outputDir = outputDir,
                deployItems = emptyList(),
                customApkSignScript = "./scripts/sign.sh",
            )

            assertTrue(result.isSuccess, "Expected export success, got: ${result.failedReason}")
            assertTrue(signRunnerPresent, "Expected CustomApkSignScriptRunner to be passed to ApkFileModifier")
            assertEquals(listOf(File(outputDir, "jugg_inc_app-debug.apk")), result.apkFiles)
            assertTrue(File(outputDir, "jugg_inc_app-debug.apk").isFile)
        }
    }

    private fun signingConfig(keystore: File?, storePassword: String?): SigningConfig = SigningConfig(
        configName = "debug",
        keystore = keystore,
        storePassword = storePassword,
        keyAlias = "alias",
        keyPassword = storePassword,
        storeType = "jks",
        enableV1Signing = true,
        enableV2Signing = true,
        enableV3Signing = false,
        enableV4Signing = false,
        isSigningReady = keystore != null && storePassword != null,
    )

    private fun createContext(
        apkInfos: List<ApkInfo>,
        signingConfig: SigningConfig? = null,
    ): ICompileContext {
        val context = mock<ICompileContext>()
        whenever(context.packageName).thenReturn("com.example.app")
        whenever(context.apkInfos).thenReturn(apkInfos)
        whenever(context.projectDir).thenReturn(folder.root)
        whenever(context.androidHome).thenReturn(TestGlobal.androidHome)
        whenever(context.cmdCompileEnv).thenReturn(emptyList())
        whenever(context.getSigningConfig(any())).thenReturn(signingConfig)
        return context
    }

    private fun createMinimalApk(name: String): File {
        val apk = folder.newFile(name)
        ZipOutputStream(apk.outputStream()).use { zos ->
            zos.putNextEntry(ZipEntry("AndroidManifest.xml"))
            zos.write("manifest".toByteArray())
            zos.closeEntry()
        }
        return apk
    }

    private fun readEntry(zip: ZipFile, path: String): String {
        val entry = zip.getEntry(path)
        assertNotNull(entry, "Missing zip entry: $path")
        return zip.getInputStream(entry).bufferedReader().readText()
    }
}
