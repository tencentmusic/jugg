package com.sickworm.intellij.jugg.cmdline.incremental

import com.sickworm.intellij.jugg.apk.ApkInfo
import com.sickworm.intellij.jugg.cmdline.CmdLine
import com.sickworm.intellij.jugg.cmdline.StdLogger
import com.sickworm.intellij.jugg.compiler.BuildTarget
import com.sickworm.intellij.jugg.deploy.CompileContextDb
import com.sickworm.intellij.jugg.deploy.FullBuildInfo
import com.sickworm.intellij.jugg.project.info.ComposeResourceDirectory
import com.sickworm.intellij.jugg.project.info.ComposeResourceInfo
import com.sickworm.intellij.jugg.project.info.ExternalBuildGeneratedLanguage
import com.sickworm.intellij.jugg.project.info.ExternalBuildGeneratedSourceDir
import com.sickworm.intellij.jugg.project.info.ExternalBuildInfo
import com.sickworm.intellij.jugg.project.info.ExternalBuildInputDir
import com.sickworm.intellij.jugg.project.info.ExternalBuildInputFilterRule
import com.sickworm.intellij.jugg.project.info.ExternalBuildPrerequisite
import com.sickworm.intellij.jugg.project.info.ExternalBuildType
import com.sickworm.intellij.jugg.project.info.JuggProjectInfo
import com.sickworm.intellij.jugg.project.info.KspInfo
import com.sickworm.intellij.jugg.project.info.LibraryDependency
import com.sickworm.intellij.jugg.project.info.ModuleBuildPathInfo
import com.sickworm.intellij.jugg.project.info.ModuleInfo
import com.sickworm.intellij.jugg.project.info.ProjectInfoSerializer
import com.sickworm.intellij.jugg.project.info.SigningConfig
import com.sickworm.intellij.jugg.project.runtime.JuggPathManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.test.assertFailsWith

class CmdLineIncrementalContractTest {

    @get:Rule
    val folder = TemporaryFolder()

    @org.junit.Before
    fun initPlatformApi() {
        CmdLine()
    }

    @Test
    fun `ParamsParser enforces required args, empty changedFiles baseline export, skipSign strictness, and default sourceProjectDir`() {
        val baseDir = folder.newFolder("base-jugg")
        val outputDir = folder.newFolder("out")
        val changedFile = folder.newFile("Main.kt")
        val customJar = folder.newFile("custom.jar")

        // Omitted changedFiles fails.
        assertFailsWith<IncrementalException> {
            ParamsParser().parse(arrayOf(
                "baseBuildJuggRootDir=${baseDir.path}",
                "outputApkDir=${outputDir.path}",
            ))
        }

        // Explicitly empty changedFiles= succeeds and defaults sourceProjectDir to baseBuildJuggRootDir.
        val emptyParams = ParamsParser().parse(arrayOf(
            "baseBuildJuggRootDir=${baseDir.path}",
            "outputApkDir=${outputDir.path}",
            "changedFiles=",
            "skipSign=true",
            "customCompilerJars=${customJar.path}",
        ))
        assertEquals(baseDir.absoluteFile.normalize(), emptyParams.sourceProjectDir)
        assertTrue(emptyParams.changedFiles.isEmpty())
        assertTrue(emptyParams.skipSign)
        assertEquals(listOf(customJar.absoluteFile.normalize()), emptyParams.customCompilerJars)

        // skipSign rejects non-boolean strings.
        assertFailsWith<IncrementalException> {
            ParamsParser().parse(arrayOf(
                "baseBuildJuggRootDir=${baseDir.path}",
                "outputApkDir=${outputDir.path}",
                "changedFiles=${changedFile.path}",
                "skipSign=yes",
            ))
        }

        // Nonexistent customCompilerJars fails.
        assertFailsWith<IncrementalException> {
            ParamsParser().parse(arrayOf(
                "baseBuildJuggRootDir=${baseDir.path}",
                "outputApkDir=${outputDir.path}",
                "changedFiles=${changedFile.path}",
                "customCompilerJars=${File(folder.root, "missing.jar").path}",
            ))
        }
    }

    @Test
    fun `CmdLineContextManager relocates module paths across project dirs while preserving out-of-project paths`() {
        assumeTrue("ANDROID_HOME must be set on test machine", !System.getenv("ANDROID_HOME").isNullOrBlank())
        val historyProjectDir = folder.newFolder("ci-origin")
        val sourceProjectDir = folder.newFolder("ci-workspace")
        val baseBuildJuggRootDir = folder.newFolder("ci-baseline")
        val externalLibFile = folder.newFile("external-shared.jar")
        val logger = StdLogger("CmdLineIncrementalContractTest")

        val pathManager = JuggPathManager(sourceProjectDir, baseBuildJuggRootDir)
        val historyJuggRoot = File(historyProjectDir, "build/jugg")
        val apkFile = File(baseBuildJuggRootDir, "app-debug.apk").apply { writeBytes(byteArrayOf(1, 2, 3, 4)) }

        // Save history project dir + compile context DB + project info snapshot.
        pathManager.historyProjectDirFile.apply {
            parentFile.mkdirs()
            writeText(historyProjectDir.path, Charsets.UTF_8)
        }
        val historyModuleRoot = File(historyProjectDir, "app")
        val relocatedModule = ModuleInfo.virtualModule.copy(
            name = "app",
            moduleType = ModuleInfo.Type.Application,
            moduleRootDir = historyModuleRoot,
            projectRootDir = historyProjectDir,
            buildVariant = "debug",
            sourceDirs = listOf(File(historyModuleRoot, "src/main/java")),
            kotlinCommonSourceDirs = listOf(File(historyModuleRoot, "src/commonMain/kotlin")),
            resourceDirs = listOf(File(historyModuleRoot, "src/main/res")),
            assetsDirs = listOf(File(historyModuleRoot, "src/main/assets")),
            manifestFile = File(historyModuleRoot, "src/main/AndroidManifest.xml"),
            buildPathInfo = ModuleBuildPathInfo(
                projectRootDir = File(historyJuggRoot, "classpath"),
                moduleRootDir = File(historyJuggRoot, "classpath/app"),
                buildVariant = "debug",
                buildDirRelativePath = "",
            ),
            signingConfigs = listOf(
                SigningConfig(
                    configName = "debug",
                    keystore = File(historyProjectDir, "signing/debug.keystore"),
                    storePassword = "p",
                    keyAlias = "a",
                    keyPassword = "k",
                    storeType = null,
                    enableV1Signing = true,
                    enableV2Signing = true,
                    enableV3Signing = false,
                    enableV4Signing = false,
                    isSigningReady = true,
                ),
            ),
            libraryDependencies = listOf(
                LibraryDependency("in-jugg", File(historyJuggRoot, "libs/in.jar"), 0L, 0L, null),
                LibraryDependency("out-of-project", externalLibFile, 0L, 0L, null),
            ),
            kspInfo = KspInfo(
                processorDependencies = listOf(LibraryDependency("ksp-proc", File(historyJuggRoot, "ksp/proc.jar"), 0L, 0L, null)),
                runtimeDependencies = listOf(LibraryDependency("ksp-rt", File(historyJuggRoot, "ksp/rt.jar"), 0L, 0L, null)),
            ),
            composeResourceInfo = ComposeResourceInfo(
                generatorClasspath = listOf(File(historyJuggRoot, "compose/gen.jar")),
                packageName = "com.example",
                publicResClass = true,
                resourceDirectories = listOf(
                    ComposeResourceDirectory("commonMain", File(historyModuleRoot, "src/commonMain/composeResources")),
                ),
                assetRelativePath = "composeResources",
            ),
            externalBuildInfos = listOf(
                ExternalBuildInfo(
                    type = ExternalBuildType.Cpp,
                    inputDirs = listOf(ExternalBuildInputDir(File(historyModuleRoot, "ext/src"), setOf(ExternalBuildInputFilterRule.CppSource))),
                    taskPath = ":app:buildCMake",
                    assetsOutputDir = File(historyModuleRoot, "ext/assets"),
                    nativeOutput = File(historyModuleRoot, "ext/jni"),
                    configFiles = listOf(File(historyModuleRoot, "ext/config.json")),
                    excludedDirs = listOf(File(historyModuleRoot, "ext/build")),
                    prerequisites = listOf(
                        ExternalBuildPrerequisite(
                            taskPath = ":app:codegen",
                            triggerGlobs = listOf("*.proto"),
                            generatedSourceDirs = listOf(
                                ExternalBuildGeneratedSourceDir(File(historyModuleRoot, "ext/gen"), ExternalBuildGeneratedLanguage.Kotlin),
                            ),
                        ),
                    ),
                ),
            ),
        )
        ProjectInfoSerializer(pathManager.gradleProjectInfoFile, logger).save(
            JuggProjectInfo(mapOf("app" to relocatedModule), agpR8Classpath = null),
        )
        CompileContextDb(pathManager.juggRootDir, pathManager.compileContextDbDir, logger).saveCompileContext(
            fullBuildInfo = FullBuildInfo("./gradlew assembleDebug", BuildTarget.APP, 1L),
            apkInfos = listOf(ApkInfo(apkFile, "com.example.app")),
            modules = mapOf("app" to relocatedModule),
        )

        val scope = CoroutineScope(Dispatchers.IO)
        val manager = CmdLineContextManager(pathManager, scope, logger)
        try {
            val ctx = manager.init(initializeApkData = false)
            val app = ctx.modules.getValue("app")
            val expectedModuleRoot = File(sourceProjectDir, "app")

            assertEquals(expectedModuleRoot, app.moduleRootDir)
            assertEquals(listOf(File(expectedModuleRoot, "src/main/java")), app.sourceDirs)
            assertEquals(listOf(File(expectedModuleRoot, "src/commonMain/kotlin")), app.kotlinCommonSourceDirs)
            assertEquals(File(baseBuildJuggRootDir, "classpath/app"), app.buildPathInfo.moduleRootDir)
            assertEquals(File(sourceProjectDir, "signing/debug.keystore"), app.signingConfigs?.single()?.keystore)
            assertEquals(File(baseBuildJuggRootDir, "libs/in.jar"), app.libraryDependencies[0].file)
            assertEquals(externalLibFile, app.libraryDependencies[1].file)
            assertEquals(File(baseBuildJuggRootDir, "ksp/proc.jar"), app.kspInfo?.processorDependencies?.single()?.file)
            assertEquals(File(baseBuildJuggRootDir, "compose/gen.jar"), app.composeResourceInfo?.generatorClasspath?.single())
            assertEquals(
                File(expectedModuleRoot, "src/commonMain/composeResources"),
                app.composeResourceInfo?.resourceDirectories?.single()?.directory,
            )
            val ext = app.externalBuildInfos.single()
            assertEquals(File(expectedModuleRoot, "ext/src"), ext.inputDirs.single().directory)
            assertEquals(File(expectedModuleRoot, "ext/assets"), ext.assetsOutputDir)
            assertEquals(File(expectedModuleRoot, "ext/jni"), ext.nativeOutput)
            assertEquals(File(expectedModuleRoot, "ext/gen"), ext.prerequisites.single().generatedSourceDirs.single().directory)
        } finally {
            scope.cancel()
            manager.disposer.dispose()
        }
    }

    @Test
    fun `CmdLineContextManager populates deployFileManager moduleInfos without triggering constRef scan when initializeApkData is true`() {
        assumeTrue("ANDROID_HOME must be set on test machine", !System.getenv("ANDROID_HOME").isNullOrBlank())
        val historyProjectDir = folder.newFolder("ci-init-origin")
        val sourceProjectDir = folder.newFolder("ci-init-workspace")
        val baseBuildJuggRootDir = folder.newFolder("ci-init-baseline")
        val logger = StdLogger("CmdLineIncrementalContractTest")

        val pathManager = JuggPathManager(sourceProjectDir, baseBuildJuggRootDir)
        val historyJuggRoot = File(historyProjectDir, "build/jugg")
        val apkFile = File(baseBuildJuggRootDir, "app-debug.apk").apply {
            java.util.zip.ZipOutputStream(outputStream()).use { zos ->
                zos.putNextEntry(java.util.zip.ZipEntry("META-INF/MANIFEST.MF"))
                zos.write("Manifest-Version: 1.0\n".toByteArray())
                zos.closeEntry()
            }
        }

        pathManager.historyProjectDirFile.apply {
            parentFile.mkdirs()
            writeText(historyProjectDir.path, Charsets.UTF_8)
        }
        val historyAppRoot = File(historyProjectDir, "app")
        val sourceAppSrc = File(sourceProjectDir, "app/src/main/java").apply { mkdirs() }
        File(sourceAppSrc, "com/example/AppMain.kt").apply {
            parentFile.mkdirs()
            writeText("package com.example\nclass AppMain")
        }
        val appModule = ModuleInfo.virtualModule.copy(
            name = "app",
            moduleType = ModuleInfo.Type.Application,
            moduleRootDir = historyAppRoot,
            projectRootDir = historyProjectDir,
            buildVariant = "debug",
            sourceDirs = listOf(File(historyAppRoot, "src/main/java")),
            buildPathInfo = ModuleBuildPathInfo(
                projectRootDir = File(historyJuggRoot, "classpath"),
                moduleRootDir = File(historyJuggRoot, "classpath/app"),
                buildVariant = "debug",
                buildDirRelativePath = "",
            ),
            gradleModuleName = "app",
        )
        ProjectInfoSerializer(pathManager.gradleProjectInfoFile, logger).save(
            JuggProjectInfo(mapOf("app" to appModule), agpR8Classpath = null),
        )
        CompileContextDb(pathManager.juggRootDir, pathManager.compileContextDbDir, logger).saveCompileContext(
            fullBuildInfo = FullBuildInfo("./gradlew assembleDebug", BuildTarget.APP, 1L),
            apkInfos = listOf(ApkInfo(apkFile, "com.example.app")),
            modules = mapOf("app" to appModule),
        )

        val scope = CoroutineScope(Dispatchers.IO)
        val manager = CmdLineContextManager(pathManager, scope, logger)
        try {
            manager.init(initializeApkData = true)
            val sourceFilesDb = File(pathManager.databaseDir, "source_files.db")
            assertTrue(
                "CI init with initializeApkData=true must populate source_files.db via updateModuleInfos",
                sourceFilesDb.exists(),
            )
            assertFalse(
                "CI init must not start async constRef full scan before explicit registerConstRefSourceDirs",
                File(pathManager.databaseDir, "const_ref.db").exists(),
            )
        } finally {
            scope.cancel()
            manager.disposer.dispose()
        }
    }

    @Test
    fun `CmdLineContextManager fails when compile context DB or historyProjectDir is missing`() {
        assumeTrue("ANDROID_HOME must be set on test machine", !System.getenv("ANDROID_HOME").isNullOrBlank())
        val sourceDir = folder.newFolder("missing-db-src")
        val juggRoot = folder.newFolder("missing-db-jugg")
        val logger = StdLogger("CmdLineIncrementalContractTest")
        val pathManager = JuggPathManager(sourceDir, juggRoot)

        val scope1 = CoroutineScope(Dispatchers.IO)
        val manager1 = CmdLineContextManager(pathManager, scope1, logger)
        try {
            assertFailsWith<IncrementalException> { manager1.init(initializeApkData = false) }
        } finally {
            scope1.cancel()
            manager1.disposer.dispose()
        }

        // Write valid compile context DB but omit historyProjectDirFile.
        val apkFile = File(juggRoot, "base.apk").apply { writeBytes(byteArrayOf(1, 2)) }
        CompileContextDb(pathManager.juggRootDir, pathManager.compileContextDbDir, logger).saveCompileContext(
            fullBuildInfo = FullBuildInfo("./gradlew assembleDebug", BuildTarget.APP, 1L),
            apkInfos = listOf(ApkInfo(apkFile, "com.example.app")),
            modules = mapOf("app" to ModuleInfo.virtualModule),
        )
        val scope2 = CoroutineScope(Dispatchers.IO)
        val manager2 = CmdLineContextManager(pathManager, scope2, logger)
        try {
            val ex = assertFailsWith<IncrementalException> { manager2.init(initializeApkData = false) }
            assertTrue(ex.message!!.contains("history project dir"))
        } finally {
            scope2.cancel()
            manager2.disposer.dispose()
        }
    }

    @Test
    fun `BuildIncrementalApkCommand enforces dirty flag, exports baseline on empty changedFiles, and validates changedFiles before marking dirty`() {
        assumeTrue("ANDROID_HOME must be set on test machine", !System.getenv("ANDROID_HOME").isNullOrBlank())
        val sourceDir = folder.newFolder("inc-src")
        val juggRoot = folder.newFolder("inc-jugg")
        val outDir = folder.newFolder("inc-out")
        val outsideFile = folder.newFile("outside.kt")
        val buildGradle = File(sourceDir, "app/build.gradle").apply { parentFile.mkdirs(); writeText("plugins {}") }
        val logger = StdLogger("CmdLineIncrementalContractTest")

        val pathManager = JuggPathManager(sourceDir, juggRoot)
        val baselineApk = File(juggRoot, "app-debug.apk").apply { writeText("baseline-apk-bytes") }
        val appModule = ModuleInfo.virtualModule.copy(
            name = "app",
            moduleType = ModuleInfo.Type.Application,
            moduleRootDir = File(sourceDir, "app"),
            projectRootDir = sourceDir,
            buildVariant = "debug",
            sourceDirs = listOf(File(sourceDir, "app/src/main/java").apply { mkdirs() }),
            buildPathInfo = ModuleBuildPathInfo(sourceDir, File(sourceDir, "app"), "debug", buildDirRelativePath = ""),
        )
        pathManager.historyProjectDirFile.apply { parentFile.mkdirs(); writeText(sourceDir.path, Charsets.UTF_8) }
        ProjectInfoSerializer(pathManager.gradleProjectInfoFile, logger).save(
            JuggProjectInfo(mapOf("app" to appModule), agpR8Classpath = null),
        )
        CompileContextDb(pathManager.juggRootDir, pathManager.compileContextDbDir, logger).saveCompileContext(
            fullBuildInfo = FullBuildInfo("./gradlew assembleDebug", BuildTarget.APP, 1L),
            apkInfos = listOf(ApkInfo(baselineApk, "com.example.app")),
            modules = mapOf("app" to appModule),
        )

        // 1. Empty changedFiles exports baseline APK without creating .dirty.
        val emptyRunOk = BuildIncrementalApkCommand(
            Params(juggRoot, sourceDir, outDir, emptyList(), emptyList(), org.apache.log4j.Level.INFO, skipSign = false),
        ).run()
        assertTrue(emptyRunOk)
        assertEquals("baseline-apk-bytes", File(outDir, "app-debug.apk").readText())
        assertFalse("Empty baseline export must not create .dirty", File(juggRoot, ".dirty").exists())

        // 2. Out-of-project changed file fails BEFORE creating .dirty.
        val outsideOk = BuildIncrementalApkCommand(
            Params(juggRoot, sourceDir, outDir, listOf(outsideFile), emptyList(), org.apache.log4j.Level.INFO, skipSign = false),
        ).run()
        assertFalse(outsideOk)
        assertFalse("Validation failure must happen before creating .dirty", File(juggRoot, ".dirty").exists())

        // 3. BuildFile in changedFiles fails BEFORE creating .dirty.
        val buildFileOk = BuildIncrementalApkCommand(
            Params(juggRoot, sourceDir, outDir, listOf(buildGradle), emptyList(), org.apache.log4j.Level.INFO, skipSign = false),
        ).run()
        assertFalse(buildFileOk)
        assertFalse("BuildFile rejection must happen before creating .dirty", File(juggRoot, ".dirty").exists())

        // 4. Pre-existing .dirty flag rejects even empty changedFiles export.
        File(juggRoot, ".dirty").createNewFile()
        val dirtyRunOk = BuildIncrementalApkCommand(
            Params(juggRoot, sourceDir, outDir, emptyList(), emptyList(), org.apache.log4j.Level.INFO, skipSign = false),
        ).run()
        assertFalse(dirtyRunOk)
    }
}
