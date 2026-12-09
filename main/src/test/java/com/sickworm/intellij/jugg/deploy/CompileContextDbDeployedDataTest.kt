package com.sickworm.intellij.jugg.deploy

import com.sickworm.intellij.jugg.apk.ApkFileUnit
import com.sickworm.intellij.jugg.apk.ApkInfo
import com.sickworm.intellij.jugg.compiler.BuildTarget
import com.sickworm.intellij.jugg.compiler.CompileOutput
import com.sickworm.intellij.jugg.mock.logger
import com.sickworm.intellij.jugg.mock.mockModule
import org.junit.After
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CompileContextDbDeployedDataTest {

    private lateinit var tempDir: File
    private lateinit var juggRootDir: File
    private lateinit var dbDir: File

    @Before
    fun setUp() {
        tempDir = Files.createTempDirectory("jugg_compile_context_deployed_data").toFile()
        juggRootDir = File(tempDir, "build/jugg")
        dbDir = File(juggRootDir, "database/compile_context.db")
    }

    @After
    fun tearDown() {
        tempDir.deleteRecursively()
    }

    @Test
    fun `updateDeployedData isolates same-path resources between app and test APKs`() {
        val db = CompileContextDb(juggRootDir, dbDir, logger)
        val appApk = File(juggRootDir, "classpath/apk/0_app-debug.apk").apply {
            parentFile.mkdirs()
            writeText("app")
        }
        val testApk = File(juggRootDir, "classpath/apk/2_features-debug-androidTest.apk").apply {
            parentFile.mkdirs()
            writeText("test")
        }
        val apkInfos = listOf(
            ApkInfo(
                files = listOf(ApkFileUnit("com.example.app", "", true, appApk)),
                applicationId = "com.example.app",
            ),
            ApkInfo(
                files = listOf(ApkFileUnit("com.example.features.test", "", true, testApk)),
                applicationId = "com.example.features.test",
                instrumentationTargetPackage = "com.example.features.test",
                instrumentationRunner = "androidx.test.runner.AndroidJUnitRunner",
            ),
        )
        db.saveCompileContext(
            FullBuildInfo("./gradlew :app:assembleDebug", BuildTarget.ANDROID_TEST, 1234L),
            apkInfos,
            mapOf(mockModule.name to mockModule),
        )

        val appStagingDir = File(tempDir, "staging/app")
        val appArsc = File(appStagingDir, "resources.arsc").apply {
            parentFile.mkdirs()
            writeText("app-arsc-content")
        }
        val testStagingDir = File(tempDir, "staging/test")
        val testArsc = File(testStagingDir, "resources.arsc").apply {
            parentFile.mkdirs()
            writeText("test-arsc-content")
        }

        db.updateDeployedData(
            listOf(
                CompileOutput(CompileOutput.Type.Res, appArsc, appStagingDir, appApk.path),
                CompileOutput(CompileOutput.Type.Res, testArsc, testStagingDir, testApk.path),
            )
        )

        val deployed = db.getDeployedData().orEmpty()
            .filter { it.type == CompileOutput.Type.Res }
            .associate { it.apkPath to it.file.readText() }

        assertEquals("app-arsc-content", deployed[appApk.path])
        assertEquals("test-arsc-content", deployed[testApk.path])
    }

    @Test
    fun `cross-runtime recovery refreshes apkInfosCache for deployed data and primary APK storage dir`() {
        // Simulate an already-running runtime instantiated before any full build existed.
        val runtimeADb = CompileContextDb(juggRootDir, dbDir, logger)
        val runtimeBDb = CompileContextDb(juggRootDir, dbDir, logger)

        val primaryApk = createApkFile("classpath/apk/0_app-debug.apk", "app-debug")
        val apkInfos = listOf(
            ApkInfo(
                files = listOf(ApkFileUnit("com.example.app", "", true, primaryApk)),
                applicationId = "com.example.app",
            ),
        )
        runtimeBDb.saveCompileContext(
            FullBuildInfo("./gradlew :app:assembleDebug", BuildTarget.APP, 1000L),
            apkInfos,
            mapOf(mockModule.name to mockModule),
        )

        val resOutput = createOutput("staging/b_res", "resources.arsc", "v1-res", CompileOutput.Type.Res, primaryApk)
        val assetOutput = createOutput("staging/b_asset", "assets/config.json", "v1-asset", CompileOutput.Type.Asset, primaryApk)
        val nativeOutput = createOutput("staging/b_native", "lib/arm64-v8a/libdemo.so", "v1-so", CompileOutput.Type.NativeLib, primaryApk)
        runtimeBDb.updateDeployedData(listOf(resOutput, assetOutput, nativeOutput))

        assertNotNull(runtimeADb.getCompileBuildPathInfoFromDb())

        val recovered = assertNotNull(runtimeADb.getDeployedData())
        assertEquals("v1-res", recovered.single { it.type == CompileOutput.Type.Res && it.apkPath == primaryApk.path }.file.readText())
        assertEquals("v1-asset", recovered.single { it.type == CompileOutput.Type.Asset && it.apkPath == primaryApk.path }.file.readText())
        assertEquals("v1-so", recovered.single { it.type == CompileOutput.Type.NativeLib && it.apkPath == primaryApk.path }.file.readText())

        // Subsequent updateDeployedData on runtime A must write primary base APK overlays to deployed/res/, not deployed/res_<hash>/.
        val updatedResOutput = createOutput("staging/a_res", "resources.arsc", "v2-res", CompileOutput.Type.Res, primaryApk)
        runtimeADb.updateDeployedData(listOf(updatedResOutput))

        val primaryResFile = File(dbDir, "deployed/res/resources.arsc")
        val suffixedResDir = File(dbDir, "deployed/res_${ApkFileUnit.getUniqueKey(primaryApk.path)}")
        assertTrue(primaryResFile.isFile)
        assertEquals("v2-res", primaryResFile.readText())
        assertFalse(suffixedResDir.exists())

        val visibleFromRuntimeB = assertNotNull(runtimeBDb.getDeployedData())
        assertEquals("v2-res", visibleFromRuntimeB.single { it.type == CompileOutput.Type.Res && it.apkPath == primaryApk.path }.file.readText())
    }

    @Test
    fun `cross-runtime variant switch refreshes stale apkInfosCache during recovery`() {
        val runtimeADb = CompileContextDb(juggRootDir, dbDir, logger)
        val variant1Apk = createApkFile("classpath/apk/0_app-debug.apk", "debug-apk")
        runtimeADb.saveCompileContext(
            FullBuildInfo("./gradlew :app:assembleDebug", BuildTarget.APP, 1000L),
            listOf(ApkInfo(listOf(ApkFileUnit("com.example.app", "", true, variant1Apk)), "com.example.app")),
            mapOf(mockModule.name to mockModule),
        )

        val runtimeBDb = CompileContextDb(juggRootDir, dbDir, logger)
        val variant2Apk = createApkFile("classpath/apk/0_app-release.apk", "release-apk")
        val variant2SplitApk = createApkFile("classpath/apk/1_feature-release.apk", "feature-apk")
        runtimeBDb.saveCompileContext(
            FullBuildInfo("./gradlew :app:assembleRelease", BuildTarget.APP, 2000L),
            listOf(
                ApkInfo(
                    files = listOf(
                        ApkFileUnit("com.example.app", "", true, variant2Apk),
                        ApkFileUnit("com.example.app", "feature", true, variant2SplitApk),
                    ),
                    applicationId = "com.example.app",
                ),
            ),
            mapOf(mockModule.name to mockModule),
        )
        runtimeBDb.updateDeployedData(
            listOf(
                createOutput("staging/v2_res", "resources.arsc", "v2-res", CompileOutput.Type.Res, variant2Apk),
                createOutput("staging/v2_split_asset", "assets/feature.txt", "v2-feature-asset", CompileOutput.Type.Asset, variant2SplitApk),
            ),
        )

        assertNotNull(runtimeADb.getCompileBuildPathInfoFromDb())
        val recovered = assertNotNull(runtimeADb.getDeployedData())
        assertEquals("v2-res", recovered.single { it.type == CompileOutput.Type.Res && it.apkPath == variant2Apk.path }.file.readText())
        assertEquals("v2-feature-asset", recovered.single { it.type == CompileOutput.Type.Asset && it.apkPath == variant2SplitApk.path }.file.readText())

        runtimeADb.updateDeployedData(
            listOf(createOutput("staging/v2_res_updated", "resources.arsc", "v2-res-updated", CompileOutput.Type.Res, variant2Apk)),
        )
        assertEquals("v2-res-updated", File(dbDir, "deployed/res/resources.arsc").readText())
        assertFalse(File(dbDir, "deployed/res_${ApkFileUnit.getUniqueKey(variant2Apk.path)}").exists())
    }

    @Test
    fun `deleteCompileContext clears apkInfosCache so subsequent handoff reloads new context`() {
        val runtimeADb = CompileContextDb(juggRootDir, dbDir, logger)
        val variant1Apk = createApkFile("classpath/apk/0_app-debug.apk", "debug-apk")
        runtimeADb.saveCompileContext(
            FullBuildInfo("./gradlew :app:assembleDebug", BuildTarget.APP, 1000L),
            listOf(ApkInfo(listOf(ApkFileUnit("com.example.app", "", true, variant1Apk)), "com.example.app")),
            mapOf(mockModule.name to mockModule),
        )

        runtimeADb.deleteCompileContext()
        assertNull(runtimeADb.getDeployedData())

        val runtimeBDb = CompileContextDb(juggRootDir, dbDir, logger)
        val variant2Apk = createApkFile("classpath/apk/0_app-staging.apk", "staging-apk")
        runtimeBDb.saveCompileContext(
            FullBuildInfo("./gradlew :app:assembleStaging", BuildTarget.APP, 2000L),
            listOf(ApkInfo(listOf(ApkFileUnit("com.example.app", "", true, variant2Apk)), "com.example.app")),
            mapOf(mockModule.name to mockModule),
        )
        runtimeBDb.updateDeployedData(
            listOf(
                createOutput("staging/s_res", "resources.arsc", "staging-res", CompileOutput.Type.Res, variant2Apk),
                createOutput("staging/s_native", "lib/arm64-v8a/libdemo.so", "staging-so", CompileOutput.Type.NativeLib, variant2Apk),
            ),
        )

        // Direct getDeployedData without prior getCompileBuildPathInfoFromDb must see variant2, not deleted variant1.
        val recovered = assertNotNull(runtimeADb.getDeployedData())
        assertEquals("staging-res", recovered.single { it.type == CompileOutput.Type.Res && it.apkPath == variant2Apk.path }.file.readText())
        assertEquals("staging-so", recovered.single { it.type == CompileOutput.Type.NativeLib && it.apkPath == variant2Apk.path }.file.readText())

        runtimeADb.updateDeployedData(
            listOf(createOutput("staging/s_res2", "resources.arsc", "staging-res-2", CompileOutput.Type.Res, variant2Apk)),
        )
        assertEquals("staging-res-2", File(dbDir, "deployed/res/resources.arsc").readText())
        assertFalse(File(dbDir, "deployed/res_${ApkFileUnit.getUniqueKey(variant2Apk.path)}").exists())
    }

    @Test
    fun `direct getDeployedData lazily loads apkInfosCache written by another runtime`() {
        val readerDb = CompileContextDb(juggRootDir, dbDir, logger)
        val otherRuntimeDb = CompileContextDb(juggRootDir, dbDir, logger)

        val primaryApk = createApkFile("classpath/apk/0_app-debug.apk", "app-debug")
        otherRuntimeDb.saveCompileContext(
            FullBuildInfo("./gradlew :app:assembleDebug", BuildTarget.APP, 1000L),
            listOf(ApkInfo(listOf(ApkFileUnit("com.example.app", "", true, primaryApk)), "com.example.app")),
            mapOf(mockModule.name to mockModule),
        )
        otherRuntimeDb.updateDeployedData(
            listOf(
                createOutput("staging/res", "resources.arsc", "res-data", CompileOutput.Type.Res, primaryApk),
                createOutput("staging/asset", "assets/data.txt", "asset-data", CompileOutput.Type.Asset, primaryApk),
                createOutput("staging/native", "lib/arm64-v8a/libfoo.so", "native-data", CompileOutput.Type.NativeLib, primaryApk),
            ),
        )

        val recovered = assertNotNull(readerDb.getDeployedData())
        assertEquals("res-data", recovered.single { it.type == CompileOutput.Type.Res && it.apkPath == primaryApk.path }.file.readText())
        assertEquals("asset-data", recovered.single { it.type == CompileOutput.Type.Asset && it.apkPath == primaryApk.path }.file.readText())
        assertEquals("native-data", recovered.single { it.type == CompileOutput.Type.NativeLib && it.apkPath == primaryApk.path }.file.readText())
    }

    @Test
    fun `updateDeployedData writes primary APK overlays to deployed res dir after cross-runtime context save`() {
        val writerDb = CompileContextDb(juggRootDir, dbDir, logger)
        val otherRuntimeDb = CompileContextDb(juggRootDir, dbDir, logger)

        val primaryApk = createApkFile("classpath/apk/0_app-debug.apk", "app-debug")
        otherRuntimeDb.saveCompileContext(
            FullBuildInfo("./gradlew :app:assembleDebug", BuildTarget.APP, 1000L),
            listOf(ApkInfo(listOf(ApkFileUnit("com.example.app", "", true, primaryApk)), "com.example.app")),
            mapOf(mockModule.name to mockModule),
        )

        writerDb.updateDeployedData(
            listOf(createOutput("staging/res_direct", "resources.arsc", "res-direct", CompileOutput.Type.Res, primaryApk)),
        )
        val primaryResFile = File(dbDir, "deployed/res/resources.arsc")
        val suffixedResDir = File(dbDir, "deployed/res_${ApkFileUnit.getUniqueKey(primaryApk.path)}")
        assertTrue(primaryResFile.isFile, "Expected primary APK resource in deployed/res/, not ${suffixedResDir.name}")
        assertEquals("res-direct", primaryResFile.readText())
        assertFalse(suffixedResDir.exists())
    }

    @Test
    fun `invalidated compile context clears stale apkInfosCache`() {
        val runtimeADb = CompileContextDb(juggRootDir, dbDir, logger)
        val variant1Apk = createApkFile("classpath/apk/0_app-debug.apk", "debug-apk")
        runtimeADb.saveCompileContext(
            FullBuildInfo("./gradlew :app:assembleDebug", BuildTarget.APP, 1000L),
            listOf(ApkInfo(listOf(ApkFileUnit("com.example.app", "", true, variant1Apk)), "com.example.app")),
            mapOf(mockModule.name to mockModule),
        )

        assertTrue(variant1Apk.delete())
        assertNull(runtimeADb.getCompileBuildPathInfoFromDb())

        val runtimeBDb = CompileContextDb(juggRootDir, dbDir, logger)
        val variant2Apk = createApkFile("classpath/apk/0_app-release.apk", "release-apk")
        runtimeBDb.saveCompileContext(
            FullBuildInfo("./gradlew :app:assembleRelease", BuildTarget.APP, 2000L),
            listOf(ApkInfo(listOf(ApkFileUnit("com.example.app", "", true, variant2Apk)), "com.example.app")),
            mapOf(mockModule.name to mockModule),
        )
        runtimeBDb.updateDeployedData(
            listOf(createOutput("staging/v2_res", "resources.arsc", "v2-res", CompileOutput.Type.Res, variant2Apk)),
        )

        val recovered = assertNotNull(runtimeADb.getDeployedData())
        assertEquals("v2-res", recovered.single { it.type == CompileOutput.Type.Res && it.apkPath == variant2Apk.path }.file.readText())
    }

    private fun createApkFile(relativePath: String, content: String): File {
        return File(juggRootDir, relativePath).apply {
            parentFile.mkdirs()
            writeText(content)
        }
    }

    private fun createOutput(
        stagingDirRelativePath: String,
        outputRelativePath: String,
        content: String,
        type: CompileOutput.Type,
        apkFile: File,
    ): CompileOutput {
        val stagingDir = File(tempDir, stagingDirRelativePath)
        val file = File(stagingDir, outputRelativePath).apply {
            parentFile.mkdirs()
            writeText(content)
        }
        return CompileOutput(type, file, stagingDir, apkFile.path)
    }
}
