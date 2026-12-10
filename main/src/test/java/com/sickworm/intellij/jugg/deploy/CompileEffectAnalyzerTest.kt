package com.sickworm.intellij.jugg.deploy

import com.intellij.openapi.diagnostic.Logger
import com.sickworm.intellij.jugg.compiler.ClassPreparation
import com.sickworm.intellij.jugg.compiler.ClassPreparationInput
import com.sickworm.intellij.jugg.compiler.CompileFile
import com.sickworm.intellij.jugg.compiler.CompileOutput
import com.sickworm.intellij.jugg.compiler.DesugarInfo
import com.sickworm.intellij.jugg.deploy.data.ClassAnalysisBatch
import com.sickworm.intellij.jugg.deploy.data.ClassFileParser
import com.sickworm.intellij.jugg.deploy.data.DeployDataGenerator
import com.sickworm.intellij.jugg.deploy.data.EffectedClassNode
import com.sickworm.intellij.jugg.deploy.data.ParsedDex
import com.sickworm.intellij.jugg.deploy.data.SourceFileManager
import com.sickworm.intellij.jugg.deploy.run.DeployItem
import com.sickworm.intellij.jugg.deploy.run.JuggDeployData
import com.sickworm.intellij.jugg.project.change.ChangedFile
import com.sickworm.intellij.jugg.project.info.ModuleInfo
import com.sickworm.intellij.jugg.project.runtime.JuggPathManager
import com.sickworm.intellij.jugg.mock.AssembleAndroidProjectOnce
import com.sickworm.intellij.jugg.mock.TestGlobal
import com.sickworm.intellij.jugg.project.info.LibraryDependency
import com.sickworm.intellij.jugg.project.info.ModuleDependency
import java.io.File
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import kotlin.metadata.jvm.JvmMetadataVersion
import kotlin.metadata.jvm.KmModule
import kotlin.metadata.jvm.KmPackageParts
import kotlin.metadata.jvm.KotlinModuleMetadata
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mockito.Mockito
import org.mockito.kotlin.any
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever

class CompileEffectAnalyzerTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun `desugar dependency extraction keeps classes in a dedicated temporary directory`() {
        val projectDir = temporaryFolder.newFolder("dependency-extraction")
        val pathManager = JuggPathManager(projectDir)
        val classPath = "com/sickworm/intellij/jugg/deploy/ClassFileLookupHelper.class"
        val classBytes = javaClass.getResourceAsStream("/$classPath")!!.use { it.readBytes() }
        val dependencyJar = File(projectDir, "dependency.jar")
        JarOutputStream(dependencyJar.outputStream()).use {
            it.putNextEntry(JarEntry(classPath))
            it.write(classBytes)
            it.closeEntry()
        }
        val module = ModuleInfo.virtualModule.copy(
            libraryDependencies = listOf(LibraryDependency("dependency", dependencyJar)),
        )
        val generator = mock<DeployDataGenerator>()
        whenever(generator.getDesugarInfo(any(), any(), any())).thenReturn(
            DesugarInfo(listOf("Lcom/sickworm/intellij/jugg/deploy/ClassFileLookupHelper;"), emptyMap(), false, null),
        )
        val analyzer = CompileEffectAnalyzer(pathManager, generator, mock(), mock())
        val outputDir = temporaryFolder.newFolder("dependency-classpath")

        analyzer.getDesugarInfo(
            ClassPreparation(emptyList()), module, mapOf(module.name to module), outputDir, File(projectDir, "base.apk"),
        )

        assertTrue(File(pathManager.tmpDir, "extracted_classes/$classPath").readBytes().contentEquals(classBytes))
        assertTrue(File(outputDir, classPath).readBytes().contentEquals(classBytes))
        assertFalse(File(pathManager.tmpDir, classPath).exists())
        assertTrue(dependencyJar.isFile)
    }

    @Test
    fun `isBootClasspathClass returns true for java stdlib classes`() {
        assertTrue("Ljava/lang/Object;".isBootClasspathClass)
        assertTrue("Ljava/lang/String;".isBootClasspathClass)
        assertTrue("Ljava/util/ArrayList;".isBootClasspathClass)
        assertTrue("Ljava/lang/Exception;".isBootClasspathClass)
        assertTrue("Ljava/lang/ref/WeakReference;".isBootClasspathClass)
        assertTrue("Ljava/lang/System;".isBootClasspathClass)
        assertTrue("Ljava/util/Objects;".isBootClasspathClass)
        assertTrue("Ljava/util/Iterator;".isBootClasspathClass)
        assertTrue("Ljava/util/List;".isBootClasspathClass)
        assertTrue("Ljava/lang/Integer;".isBootClasspathClass)
        assertTrue("Ljava/lang/Boolean;".isBootClasspathClass)
        assertTrue("Ljava/lang/Class;".isBootClasspathClass)
        assertTrue("Ljava/lang/StringBuilder;".isBootClasspathClass)
    }

    @Test
    fun `isBootClasspathClass returns true for android SDK classes`() {
        assertTrue("Landroid/view/View;".isBootClasspathClass)
        assertTrue("Landroid/widget/Toast;".isBootClasspathClass)
        assertTrue("Landroid/os/Bundle;".isBootClasspathClass)
        assertTrue("Landroid/content/Context;".isBootClasspathClass)
        assertTrue("Landroid/content/Intent;".isBootClasspathClass)
        assertTrue("Landroid/content/IntentFilter;".isBootClasspathClass)
        assertTrue("Landroid/content/res/Resources;".isBootClasspathClass)
        assertTrue("Landroid/os/Handler;".isBootClasspathClass)
        assertTrue("Landroid/os/SystemClock;".isBootClasspathClass)
        assertTrue("Landroid/text/TextUtils;".isBootClasspathClass)
        assertTrue("Landroid/view/LayoutInflater;".isBootClasspathClass)
        assertTrue("Landroid/view/ViewGroup;".isBootClasspathClass)
        assertTrue("Landroid/view/Window;".isBootClasspathClass)
        assertTrue("Landroid/view/animation/AlphaAnimation;".isBootClasspathClass)
        assertTrue("Landroid/view/animation/ScaleAnimation;".isBootClasspathClass)
        assertTrue("Landroid/view/animation/AnimationSet;".isBootClasspathClass)
        assertTrue("Landroid/widget/ImageView;".isBootClasspathClass)
        assertTrue("Landroid/widget/RelativeLayout;".isBootClasspathClass)
        assertTrue("Landroid/widget/RelativeLayout\$LayoutParams;".isBootClasspathClass)
        assertTrue("Landroid/app/ActivityManager;".isBootClasspathClass)
        assertTrue("Landroid/app/ActivityManager\$MemoryInfo;".isBootClasspathClass)
        assertTrue("Landroid/provider/Settings;".isBootClasspathClass)
        assertTrue("Landroid/provider/Settings\$Global;".isBootClasspathClass)
    }

    @Test
    fun `isBootClasspathClass returns true for javax and dalvik classes`() {
        assertTrue("Ljavax/crypto/Cipher;".isBootClasspathClass)
        assertTrue("Ljavax/net/ssl/SSLContext;".isBootClasspathClass)
        assertTrue("Ldalvik/system/DexFile;".isBootClasspathClass)
        assertTrue("Ldalvik/system/PathClassLoader;".isBootClasspathClass)
    }

    @Test
    fun `isBootClasspathClass returns false for androidx classes`() {
        assertFalse("Landroidx/fragment/app/Fragment;".isBootClasspathClass)
        assertFalse("Landroidx/lifecycle/LiveData;".isBootClasspathClass)
        assertFalse("Landroidx/lifecycle/ViewModelProvider;".isBootClasspathClass)
        assertFalse("Landroidx/constraintlayout/widget/ConstraintLayout\$LayoutParams;".isBootClasspathClass)
        assertFalse("Landroidx/fragment/app/FragmentManager;".isBootClasspathClass)
    }

    @Test
    fun `isBootClasspathClass returns false for app classes`() {
        assertFalse("Lcom/example/MyActivity;".isBootClasspathClass)
        assertFalse("Lcom/tencent/wemusic/ui/main/activity/MainTabActivity;".isBootClasspathClass)
        assertFalse("Lcom/tencent/wemusic/ui/main/utils/ListenGuideReportUtils;".isBootClasspathClass)
    }

    @Test
    fun `isBootClasspathClass returns false for kotlin stdlib classes`() {
        assertFalse("Lkotlin/collections/CollectionsKt;".isBootClasspathClass)
        assertFalse("Lkotlinx/coroutines/Dispatchers;".isBootClasspathClass)
    }

    @Test
    fun `isBootClasspathClass returns false for obfuscated classes`() {
        assertFalse("Lxxx/oig;".isBootClasspathClass)
        assertFalse("Lxxx/eig;".isBootClasspathClass)
        assertFalse("Lxxx/iig;".isBootClasspathClass)
    }

    @Test
    fun `isBootClasspathClass returns false for third party library classes`() {
        assertFalse("Lcom/google/android/material/tabs/TabLayout;".isBootClasspathClass)
        assertFalse("Lcom/appsflyer/MultipleInstallBroadcastReceiver;".isBootClasspathClass)
    }

    @Test
    fun `getRecompileFiles passes changed source paths to const ref on first round`() {
        val deployDataGenerator = mockDeployDataGenerator()
        val analyzer = newAnalyzer(deployDataGenerator)
        val sourceFile = File.createTempFile("MainTabActivity", ".java")
        sourceFile.deleteOnExit()
        val changedFile = ChangedFile(
            type = CompileFile.Type.Java,
            file = sourceFile,
            baseDir = sourceFile.parentFile,
            module = ModuleInfo.virtualModule,
        )

        analyzer.getRecompileFiles(
            stagingFiles = emptyList(),
            compiledFiles = listOf(changedFile),
            moduleInfos = emptyMap(),
            isMinified = false,
            isCompilingEffectedSourceFiles = false,
            classObfuscator = null,
        )

        verify(deployDataGenerator).buildDeployData(
            items = eq(emptyList<DeployItem>()),
            isWarmUp = eq(false),
            isNeedCheckRecompile = eq(true),
            isNeedCheckRecompileMinifyRemovedClass = eq(false),
            isCompilingEffectedSourceFiles = eq(false),
            constRefChangedSourcePaths = eq(listOf(sourceFile.stdAbsPath)),
        )
    }

    @Test
    fun `getRecompileFiles skips const ref changed source paths on effected source round`() {
        val deployDataGenerator = mockDeployDataGenerator()
        val analyzer = newAnalyzer(deployDataGenerator)
        val sourceFile = File.createTempFile("ColdSplashAdActivity", ".kt")
        sourceFile.deleteOnExit()
        val changedFile = ChangedFile(
            type = CompileFile.Type.Kotlin,
            file = sourceFile,
            baseDir = sourceFile.parentFile,
            module = ModuleInfo.virtualModule,
        )

        analyzer.getRecompileFiles(
            stagingFiles = emptyList(),
            compiledFiles = listOf(changedFile),
            moduleInfos = emptyMap(),
            isMinified = false,
            isCompilingEffectedSourceFiles = true,
            classObfuscator = null,
        )

        verify(deployDataGenerator).buildDeployData(
            items = eq(emptyList<DeployItem>()),
            isWarmUp = eq(false),
            isNeedCheckRecompile = eq(true),
            isNeedCheckRecompileMinifyRemovedClass = eq(false),
            isCompilingEffectedSourceFiles = eq(true),
            constRefChangedSourcePaths = eq(emptyList()),
        )
    }

    @Test
    fun `getDesugarInfo includes superclass chain in d8 classpath`() {
        val projectInfo = AssembleAndroidProjectOnce.getProjectInfo()
        val appModule = projectInfo.modules.getValue("app")
        val javaClassPath = appModule.buildPathInfo.javaClassPath
        val childClass = File(
            javaClassPath,
            "com/sickworm/jugg/demo/testcase/defaultinterface/ParentOverrideChildClass.class",
        )
        val childBytes = childClass.readBytes()
        val deployDataGenerator = mock<DeployDataGenerator>()
        whenever(deployDataGenerator.getDesugarInfo(any(), any(), any())).thenReturn(
            DesugarInfo(
                allInterfacesWithDefaultMethod = listOf(
                    "Lcom/sickworm/jugg/demo/testcase/defaultinterface/ParentOverrideChildInterface;",
                    "Lcom/sickworm/jugg/demo/testcase/defaultinterface/ParentOverrideDefaultInterface;",
                ),
                coreLibraryRewriteClassMap = emptyMap(),
                isNeedRewriteCoreLibrary = false,
                desugaredLibraryConfiguration = null,
            )
        )
        val outputDir = temporaryFolder.newFolder("desugar-classpath")
        val analyzer = CompileEffectAnalyzer(
            pathManager = JuggPathManager(TestGlobal.projectRootDir),
            deployDataGenerator = deployDataGenerator,
            sourceFileManager = mock(),
            logger = mock(),
        )

        analyzer.getDesugarInfo(
            preparation = ClassPreparation(
                inputs = listOf(
                    ClassPreparationInput(
                        CompileFile(CompileFile.Type.Class, childClass, javaClassPath, appModule),
                        childBytes,
                        ClassAnalysisBatch.from(listOf(ClassFileParser.analyze(childBytes))),
                    ),
                ),
            ),
            moduleInfo = appModule,
            moduleInfos = projectInfo.modules,
            toDir = outputDir,
            apkFile = TestGlobal.apkFile,
        )

        assertTrue(
            File(
                outputDir,
                "com/sickworm/jugg/demo/testcase/defaultinterface/ParentOverrideChildInterface.class",
            ).exists()
        )
        assertTrue(
            File(
                outputDir,
                "com/sickworm/jugg/demo/testcase/defaultinterface/ParentOverrideDefaultInterface.class",
            ).exists()
        )
        assertTrue(
            File(
                outputDir,
                "com/sickworm/jugg/demo/testcase/defaultinterface/ParentOverrideBaseClass.class",
            ).exists()
        )
        assertTrue(
            File(
                outputDir,
                "com/sickworm/jugg/demo/testcase/defaultinterface/ParentOverrideRootClass.class",
            ).exists()
        )
    }

    @Test
    fun `getDesugarInfo copies transformer required classpath without default interfaces`() {
        val projectInfo = AssembleAndroidProjectOnce.getProjectInfo()
        val appModule = projectInfo.modules.getValue("app")
        val javaClassPath = appModule.buildPathInfo.javaClassPath
        val childClass = File(
            javaClassPath,
            "com/sickworm/jugg/demo/testcase/defaultinterface/ParentOverrideChildClass.class",
        )
        val childBytes = childClass.readBytes()
        val requiredClass = File(
            javaClassPath,
            "com/sickworm/jugg/demo/testcase/defaultinterface/ParentOverrideRootClass.class",
        )
        val compileFile = CompileFile(CompileFile.Type.Class, childClass, javaClassPath, appModule)
        val deployDataGenerator = mock<DeployDataGenerator>()
        whenever(deployDataGenerator.getDesugarInfo(any(), any(), any())).thenReturn(
            DesugarInfo(
                allInterfacesWithDefaultMethod = emptyList(),
                coreLibraryRewriteClassMap = emptyMap(),
                isNeedRewriteCoreLibrary = false,
                desugaredLibraryConfiguration = null,
            ),
        )
        val outputDir = temporaryFolder.newFolder("transformer-classpath")
        val analyzer = CompileEffectAnalyzer(
            pathManager = JuggPathManager(TestGlobal.projectRootDir),
            deployDataGenerator = deployDataGenerator,
            sourceFileManager = mock(),
            logger = mock(),
        )

        analyzer.getDesugarInfo(
            preparation = ClassPreparation(
                inputs = listOf(
                    ClassPreparationInput(
                        compileFile,
                        childBytes,
                        ClassAnalysisBatch.from(listOf(ClassFileParser.analyze(childBytes))),
                    ),
                ),
                requiredClasspathFiles = listOf(
                    CompileFile(CompileFile.Type.Class, requiredClass, javaClassPath, appModule),
                ),
            ),
            moduleInfo = appModule,
            moduleInfos = projectInfo.modules,
            toDir = outputDir,
            apkFile = TestGlobal.apkFile,
        )

        assertTrue(
            File(
                outputDir,
                "com/sickworm/jugg/demo/testcase/defaultinterface/ParentOverrideRootClass.class",
            ).exists(),
        )
    }

    @Test
    fun `top level facade effects are detected for modern and legacy metadata`() {
        val versions = listOf(JvmMetadataVersion(1, 1, 16)) + (4..9).map { JvmMetadataVersion(1, it) } +
            (0..4).map { JvmMetadataVersion(2, it) }
        versions.forEach { version ->
            val classpath = temporaryFolder.newFolder()
            val metadata = KmModule().apply {
                packageParts["example"] = KmPackageParts(
                    mutableListOf("example/ExtensionsKt"), mutableMapOf(),
                )
            }
            File(classpath, "META-INF/app.kotlin_module").apply {
                parentFile.mkdirs()
                writeBytes(KotlinModuleMetadata(
                    metadata, version,
                ).write())
            }
            val module = mock<ModuleInfo>(defaultAnswer = Mockito.RETURNS_DEEP_STUBS)
            whenever(module.buildPathInfo.kotlinClassPath).thenReturn(classpath)
            val caller = File(classpath, "Caller.kt").apply { writeText("class Caller") }
            val plain = File(classpath, "Plain.kt").apply { writeText("class Plain") }
            val generator = mockDeployDataGenerator()
            whenever(generator.buildDeployData(
                items = any(), isWarmUp = any(), isNeedCheckRecompile = any(),
                isNeedCheckRecompileMinifyRemovedClass = any(),
                isCompilingEffectedSourceFiles = any(), constRefChangedSourcePaths = any(),
            )).thenReturn(emptyDeployData().copy(effectedClassNodes = listOf(
                EffectedClassNode(
                    "Lexample/Caller;", "Caller.kt", listOf("Lexample/ExtensionsKt;"),
                    EffectedClassNode.EffectedType.SOURCE,
                ),
                EffectedClassNode("Lexample/Plain;", "Plain.kt", listOf("Lexample/RegularClass;"),
                    EffectedClassNode.EffectedType.SOURCE),
            )))

            val result = newAnalyzer(generator).getRecompileFiles(
                emptyList(), listOf(caller, plain).map { ChangedFile(CompileFile.Type.Kotlin, it, classpath, module) },
                emptyMap(), false, false, null,
            )

            assertEquals(setOf(caller.absolutePath), result.topLevelFacadeEffectedSourcePaths,
                "Kotlin $version facade effects")
        }
    }

    @Test
    fun `getRecompileFiles narrows effected source to upward active modules and excludes inactive sibling and downstream modules`() {
        val projectDir = temporaryFolder.newFolder("upward-active-filter")
        val common = testModule(projectDir, "common", gradleModuleName = "common")
        val mPlayer = testModule(projectDir, "m_player", deps = listOf("common"), gradleModuleName = "m_player")
        val mPlayerCn = testModule(projectDir, "m_player_cn", deps = listOf("common"), gradleModuleName = null)
        val mPlayerJp = testModule(projectDir, "m_player_jp", deps = listOf("common"), gradleModuleName = null)
        val app = testModule(
            projectDir,
            "app",
            type = ModuleInfo.Type.Application,
            deps = listOf("m_player", "common"),
            runtimeDeps = listOf("m_player", "common"),
            gradleModuleName = "app",
        )
        val moduleInfos = listOf(app, mPlayer, common, mPlayerCn, mPlayerJp).associateBy { it.name }

        val mPlayerTv = createSourceFile(mPlayer, "com/tcl/player/TVActivity.kt")
        val mPlayerCnTv = createSourceFile(mPlayerCn, "com/tcl/player/TVActivity.kt")
        val mPlayerJpTv = createSourceFile(mPlayerJp, "com/tcl/player/TVActivity.kt")
        val commonTv = createSourceFile(common, "com/tcl/player/TVActivity.kt")

        val stagingRoot = temporaryFolder.newFolder("staging-upward")
        val lambdaDex = File(stagingRoot, "com/tcl/player/TVActivity\$\$ExternalSyntheticLambda1.dex").apply {
            parentFile.mkdirs()
            writeBytes(byteArrayOf(1))
        }
        val generator = mockDeployDataGeneratorWithEffect(
            EffectedClassNode(
                className = "Lcom/tcl/player/TVActivity;",
                sourceFileName = "TVActivity.kt",
                effectedByClasses = listOf("Lcom/tcl/player/TVActivity\$\$ExternalSyntheticLambda1;"),
                effectedType = EffectedClassNode.EffectedType.SOURCE,
            ),
        )
        val sourceFileManager = mock<SourceFileManager>()
        whenever(sourceFileManager.getFiles(listOf("TVActivity.kt"))).thenReturn(
            listOf(mPlayerJpTv, mPlayerCnTv, commonTv, mPlayerTv),
        )

        val result = newAnalyzer(generator, sourceFileManager).getRecompileFiles(
            stagingFiles = listOf(CompileOutput(CompileOutput.Type.Dex, lambdaDex, stagingRoot, relativeModule = mPlayer)),
            compiledFiles = listOf(ChangedFile(CompileFile.Type.Kotlin, mPlayerTv, mPlayer.sourceDirs.first(), mPlayer)),
            moduleInfos = moduleInfos,
            isMinified = false,
            isCompilingEffectedSourceFiles = false,
            classObfuscator = null,
            activeRootModules = listOf(app),
        )

        assertEquals(listOf(mPlayerTv), result.effectedSourceFiles)
    }

    @Test
    fun `getRecompileFiles excludes inactive modules that share a changed common dependency`() {
        val projectDir = temporaryFolder.newFolder("shared-common-filter")
        val common = testModule(projectDir, "common", gradleModuleName = "common")
        val mPlayer = testModule(projectDir, "m_player", deps = listOf("common"), gradleModuleName = "m_player")
        // Flavor module configured in settings.gradle but excluded from app's active variant
        val mPlayerCn = testModule(projectDir, "m_player_cn", deps = listOf("common"), gradleModuleName = "m_player_cn")
        // IDE-only unmerged flavor module
        val mPlayerJp = testModule(projectDir, "m_player_jp", deps = listOf("common"), gradleModuleName = null)
        val app = testModule(
            projectDir,
            "app",
            type = ModuleInfo.Type.Application,
            deps = listOf("m_player", "common"),
            runtimeDeps = listOf("m_player", "common"),
            gradleModuleName = "app",
        )
        val moduleInfos = listOf(app, mPlayer, common, mPlayerCn, mPlayerJp).associateBy { it.name }

        val commonBase = createSourceFile(common, "com/tcl/common/BaseActivity.kt")
        val mPlayerTv = createSourceFile(mPlayer, "com/tcl/player/TVActivity.kt")
        val mPlayerCnTv = createSourceFile(mPlayerCn, "com/tcl/player/TVActivity.kt")
        val mPlayerJpTv = createSourceFile(mPlayerJp, "com/tcl/player/TVActivity.kt")

        val stagingRoot = temporaryFolder.newFolder("staging-common")
        val baseDex = File(stagingRoot, "com/tcl/common/BaseActivity.dex").apply {
            parentFile.mkdirs()
            writeBytes(byteArrayOf(1))
        }
        val generator = mockDeployDataGeneratorWithEffect(
            EffectedClassNode(
                className = "Lcom/tcl/player/TVActivity;",
                sourceFileName = "TVActivity.kt",
                effectedByClasses = listOf("Lcom/tcl/common/BaseActivity;"),
                effectedType = EffectedClassNode.EffectedType.SOURCE,
            ),
        )
        val sourceFileManager = mock<SourceFileManager>()
        whenever(sourceFileManager.getFiles(listOf("TVActivity.kt"))).thenReturn(
            listOf(mPlayerCnTv, mPlayerJpTv, mPlayerTv),
        )

        val result = newAnalyzer(generator, sourceFileManager).getRecompileFiles(
            stagingFiles = listOf(CompileOutput(CompileOutput.Type.Dex, baseDex, stagingRoot, relativeModule = common)),
            compiledFiles = listOf(ChangedFile(CompileFile.Type.Kotlin, commonBase, common.sourceDirs.first(), common)),
            moduleInfos = moduleInfos,
            isMinified = false,
            isCompilingEffectedSourceFiles = false,
            classObfuscator = null,
            activeRootModules = listOf(app),
        )

        assertEquals(listOf(mPlayerTv), result.effectedSourceFiles)
    }

    @Test
    fun `getRecompileFiles narrows same-named files in active modules by package path`() {
        val projectDir = temporaryFolder.newFolder("package-filter")
        val common = testModule(projectDir, "common", gradleModuleName = "common")
        val modA = testModule(projectDir, "mod_a", deps = listOf("common"), gradleModuleName = "mod_a")
        val modB = testModule(projectDir, "mod_b", deps = listOf("common"), gradleModuleName = "mod_b")
        val app = testModule(
            projectDir,
            "app",
            type = ModuleInfo.Type.Application,
            deps = listOf("mod_a", "mod_b", "common"),
            runtimeDeps = listOf("mod_a", "mod_b", "common"),
            gradleModuleName = "app",
        )
        val moduleInfos = listOf(app, modA, modB, common).associateBy { it.name }

        val commonCore = createSourceFile(common, "com/example/common/Core.kt")
        val modAUtils = createSourceFile(modA, "com/example/alpha/Utils.kt")
        val modBUtils = createSourceFile(modB, "com/example/beta/Utils.kt")

        val stagingRoot = temporaryFolder.newFolder("staging-pkg")
        val coreDex = File(stagingRoot, "com/example/common/Core.dex").apply {
            parentFile.mkdirs()
            writeBytes(byteArrayOf(1))
        }
        val generator = mockDeployDataGeneratorWithEffect(
            EffectedClassNode(
                className = "Lcom/example/alpha/UtilsKt;",
                sourceFileName = "Utils.kt",
                effectedByClasses = listOf("Lcom/example/common/Core;"),
                effectedType = EffectedClassNode.EffectedType.SOURCE,
            ),
        )
        val sourceFileManager = mock<SourceFileManager>()
        whenever(sourceFileManager.getFiles(listOf("Utils.kt"))).thenReturn(listOf(modAUtils, modBUtils))

        val result = newAnalyzer(generator, sourceFileManager).getRecompileFiles(
            stagingFiles = listOf(CompileOutput(CompileOutput.Type.Dex, coreDex, stagingRoot, relativeModule = common)),
            compiledFiles = listOf(ChangedFile(CompileFile.Type.Kotlin, commonCore, common.sourceDirs.first(), common)),
            moduleInfos = moduleInfos,
            isMinified = false,
            isCompilingEffectedSourceFiles = false,
            classObfuscator = null,
            activeRootModules = listOf(app),
        )

        assertEquals(listOf(modAUtils), result.effectedSourceFiles)
    }

    @Test
    fun `getRecompileFiles falls back when kotlin file directory does not match package`() {
        val projectDir = temporaryFolder.newFolder("kotlin-custom-dir")
        val common = testModule(projectDir, "common", gradleModuleName = "common")
        val modA = testModule(projectDir, "mod_a", deps = listOf("common"), gradleModuleName = "mod_a")
        val modInactive = testModule(projectDir, "mod_inactive", deps = listOf("common"), gradleModuleName = null)
        val app = testModule(
            projectDir,
            "app",
            type = ModuleInfo.Type.Application,
            deps = listOf("mod_a", "common"),
            runtimeDeps = listOf("mod_a", "common"),
            gradleModuleName = "app",
        )
        val moduleInfos = listOf(app, modA, common, modInactive).associateBy { it.name }

        val commonCore = createSourceFile(common, "com/example/common/Core.kt")
        val modAHelper = createSourceFile(modA, "custom/Helper.kt")
        val inactiveHelper = createSourceFile(modInactive, "custom/Helper.kt")

        val stagingRoot = temporaryFolder.newFolder("staging-custom-dir")
        val coreDex = File(stagingRoot, "com/example/common/Core.dex").apply {
            parentFile.mkdirs()
            writeBytes(byteArrayOf(1))
        }
        val generator = mockDeployDataGeneratorWithEffect(
            EffectedClassNode(
                className = "Lcom/example/foo/Helper;",
                sourceFileName = "Helper.kt",
                effectedByClasses = listOf("Lcom/example/common/Core;"),
                effectedType = EffectedClassNode.EffectedType.SOURCE,
            ),
        )
        val sourceFileManager = mock<SourceFileManager>()
        whenever(sourceFileManager.getFiles(listOf("Helper.kt"))).thenReturn(listOf(inactiveHelper, modAHelper))

        val result = newAnalyzer(generator, sourceFileManager).getRecompileFiles(
            stagingFiles = listOf(CompileOutput(CompileOutput.Type.Dex, coreDex, stagingRoot, relativeModule = common)),
            compiledFiles = listOf(ChangedFile(CompileFile.Type.Kotlin, commonCore, common.sourceDirs.first(), common)),
            moduleInfos = moduleInfos,
            isMinified = false,
            isCompilingEffectedSourceFiles = false,
            classObfuscator = null,
            activeRootModules = listOf(app),
        )

        assertEquals(listOf(modAHelper), result.effectedSourceFiles)
    }

    @Test
    fun `getRecompileFiles retains gradle dynamic module when active closure misses and drops unmerged ide module`() {
        val projectDir = temporaryFolder.newFolder("dynamic-vs-ide-only")
        val common = testModule(projectDir, "common", gradleModuleName = "common")
        val dynamicBiz = testModule(projectDir, "dynamic_biz", deps = listOf("common"), gradleModuleName = "dynamic_biz")
        val staleIdeCn = testModule(projectDir, "stale_ide_cn", deps = listOf("common"), gradleModuleName = null)
        val app = testModule(
            projectDir,
            "app",
            type = ModuleInfo.Type.Application,
            deps = listOf("common"),
            runtimeDeps = listOf("common"),
            gradleModuleName = "app",
        )
        val moduleInfos = listOf(app, common, dynamicBiz, staleIdeCn).associateBy { it.name }

        val commonCore = createSourceFile(common, "com/example/common/Core.kt")
        val dynActivity = createSourceFile(dynamicBiz, "com/example/dyn/DynActivity.kt")
        val staleDynActivity = createSourceFile(staleIdeCn, "com/example/dyn/DynActivity.kt")
        val staleAarCollision = createSourceFile(staleIdeCn, "com/example/aar/AarOnly.kt")

        val stagingRoot = temporaryFolder.newFolder("staging-dyn")
        val coreDex = File(stagingRoot, "com/example/common/Core.dex").apply {
            parentFile.mkdirs()
            writeBytes(byteArrayOf(1))
        }
        val generator = mockDeployDataGeneratorWithEffect(
            EffectedClassNode(
                className = "Lcom/example/dyn/DynActivity;",
                sourceFileName = "DynActivity.kt",
                effectedByClasses = listOf("Lcom/example/common/Core;"),
                effectedType = EffectedClassNode.EffectedType.SOURCE,
            ),
            EffectedClassNode(
                className = "Lcom/example/aar/AarOnly;",
                sourceFileName = "AarOnly.kt",
                effectedByClasses = listOf("Lcom/example/common/Core;"),
                effectedType = EffectedClassNode.EffectedType.SOURCE,
            ),
        )
        val sourceFileManager = mock<SourceFileManager>()
        whenever(sourceFileManager.getFiles(listOf("DynActivity.kt", "AarOnly.kt"))).thenReturn(
            listOf(dynActivity, staleDynActivity, staleAarCollision),
        )

        val result = newAnalyzer(generator, sourceFileManager).getRecompileFiles(
            stagingFiles = listOf(CompileOutput(CompileOutput.Type.Dex, coreDex, stagingRoot, relativeModule = common)),
            compiledFiles = listOf(ChangedFile(CompileFile.Type.Kotlin, commonCore, common.sourceDirs.first(), common)),
            moduleInfos = moduleInfos,
            isMinified = false,
            isCompilingEffectedSourceFiles = false,
            classObfuscator = null,
            activeRootModules = listOf(app),
        )

        assertEquals(listOf(dynActivity), result.effectedSourceFiles)
    }

    @Test
    fun `getRecompileFiles uses per-class trigger module when multiple modules are compiled together`() {
        val projectDir = temporaryFolder.newFolder("multi-module-trigger")
        val common = testModule(projectDir, "common", gradleModuleName = "common")
        val mPlayer = testModule(projectDir, "m_player", deps = listOf("common"), gradleModuleName = "m_player")
        val app = testModule(
            projectDir,
            "app",
            type = ModuleInfo.Type.Application,
            deps = listOf("m_player", "common"),
            runtimeDeps = listOf("m_player", "common"),
            gradleModuleName = "app",
        )
        val moduleInfos = listOf(app, mPlayer, common).associateBy { it.name }

        val playerA = createSourceFile(mPlayer, "com/tcl/player/A.kt")
        val commonB = createSourceFile(common, "com/tcl/common/B.kt")
        val playerHelper = createSourceFile(mPlayer, "com/tcl/shared/Helper.kt")
        val commonHelper = createSourceFile(common, "com/tcl/shared/Helper.kt")

        val stagingRoot = temporaryFolder.newFolder("staging-multi")
        val playerADex = File(stagingRoot, "com/tcl/player/A.dex").apply {
            parentFile.mkdirs()
            writeBytes(byteArrayOf(1))
        }
        val commonBDex = File(stagingRoot, "com/tcl/common/B.dex").apply {
            parentFile.mkdirs()
            writeBytes(byteArrayOf(1))
        }
        val generator = mockDeployDataGeneratorWithEffect(
            EffectedClassNode(
                className = "Lcom/tcl/shared/Helper;",
                sourceFileName = "Helper.kt",
                effectedByClasses = listOf("Lcom/tcl/player/A;"),
                effectedType = EffectedClassNode.EffectedType.SOURCE,
            ),
        )
        val sourceFileManager = mock<SourceFileManager>()
        whenever(sourceFileManager.getFiles(listOf("Helper.kt"))).thenReturn(listOf(commonHelper, playerHelper))

        val result = newAnalyzer(generator, sourceFileManager).getRecompileFiles(
            stagingFiles = listOf(
                CompileOutput(CompileOutput.Type.Dex, playerADex, stagingRoot, relativeModule = mPlayer),
                CompileOutput(CompileOutput.Type.Dex, commonBDex, stagingRoot, relativeModule = common),
            ),
            compiledFiles = listOf(
                ChangedFile(CompileFile.Type.Kotlin, playerA, mPlayer.sourceDirs.first(), mPlayer),
                ChangedFile(CompileFile.Type.Kotlin, commonB, common.sourceDirs.first(), common),
            ),
            moduleInfos = moduleInfos,
            isMinified = false,
            isCompilingEffectedSourceFiles = false,
            classObfuscator = null,
            activeRootModules = listOf(app),
        )

        assertEquals(listOf(playerHelper), result.effectedSourceFiles)
    }

    @Test
    fun `getRecompileFiles prefers active custom-dir kotlin file over inactive package-matching file`() {
        val projectDir = temporaryFolder.newFolder("mixed-custom-dir")
        val common = testModule(projectDir, "common", gradleModuleName = "common")
        val activeMod = testModule(projectDir, "mod_active", deps = listOf("common"), gradleModuleName = "mod_active")
        val inactiveMod = testModule(projectDir, "mod_inactive", deps = listOf("common"), gradleModuleName = null)
        val app = testModule(
            projectDir,
            "app",
            type = ModuleInfo.Type.Application,
            deps = listOf("mod_active", "common"),
            runtimeDeps = listOf("mod_active", "common"),
            gradleModuleName = "app",
        )
        val moduleInfos = listOf(app, activeMod, common, inactiveMod).associateBy { it.name }

        val commonCore = createSourceFile(common, "com/example/common/Core.kt")
        val activeCustomFoo = createSourceFile(activeMod, "custom/Foo.kt")
        val inactivePackageFoo = createSourceFile(inactiveMod, "com/example/p/Foo.kt")

        val stagingRoot = temporaryFolder.newFolder("staging-mixed-custom")
        val coreDex = File(stagingRoot, "com/example/common/Core.dex").apply {
            parentFile.mkdirs()
            writeBytes(byteArrayOf(1))
        }
        val generator = mockDeployDataGeneratorWithEffect(
            EffectedClassNode(
                className = "Lcom/example/p/Foo;",
                sourceFileName = "Foo.kt",
                effectedByClasses = listOf("Lcom/example/common/Core;"),
                effectedType = EffectedClassNode.EffectedType.SOURCE,
            ),
        )
        val sourceFileManager = mock<SourceFileManager>()
        whenever(sourceFileManager.getFiles(listOf("Foo.kt"))).thenReturn(
            listOf(inactivePackageFoo, activeCustomFoo),
        )

        val result = newAnalyzer(generator, sourceFileManager).getRecompileFiles(
            stagingFiles = listOf(CompileOutput(CompileOutput.Type.Dex, coreDex, stagingRoot, relativeModule = common)),
            compiledFiles = listOf(ChangedFile(CompileFile.Type.Kotlin, commonCore, common.sourceDirs.first(), common)),
            moduleInfos = moduleInfos,
            isMinified = false,
            isCompilingEffectedSourceFiles = false,
            classObfuscator = null,
            activeRootModules = listOf(app),
        )

        assertEquals(listOf(activeCustomFoo), result.effectedSourceFiles)
    }

    @Test
    fun `getRecompileFiles retains shared source root regardless of module map iteration order`() {
        val projectDir = temporaryFolder.newFolder("shared-source-root")
        val sharedSrcDir = File(projectDir, "shared/src/main/java").apply { mkdirs() }
        val common = testModule(projectDir, "common", gradleModuleName = "common")
        val activeMod = testModule(projectDir, "mod_active", deps = listOf("common"), gradleModuleName = "mod_active")
            .copy(sourceDirs = listOf(sharedSrcDir))
        val inactiveMod = testModule(projectDir, "mod_inactive", deps = listOf("common"), gradleModuleName = null)
            .copy(sourceDirs = listOf(sharedSrcDir))
        val app = testModule(
            projectDir,
            "app",
            type = ModuleInfo.Type.Application,
            deps = listOf("mod_active", "common"),
            runtimeDeps = listOf("mod_active", "common"),
            gradleModuleName = "app",
        )

        val commonCore = createSourceFile(common, "com/example/common/Core.kt")
        val sharedFile = File(sharedSrcDir, "com/example/shared/Shared.kt").apply {
            parentFile.mkdirs()
            writeText("// shared")
        }
        val stagingRoot = temporaryFolder.newFolder("staging-shared-root")
        val coreDex = File(stagingRoot, "com/example/common/Core.dex").apply {
            parentFile.mkdirs()
            writeBytes(byteArrayOf(1))
        }
        val generator = mockDeployDataGeneratorWithEffect(
            EffectedClassNode(
                className = "Lcom/example/shared/Shared;",
                sourceFileName = "Shared.kt",
                effectedByClasses = listOf("Lcom/example/common/Core;"),
                effectedType = EffectedClassNode.EffectedType.SOURCE,
            ),
        )
        val sourceFileManager = mock<SourceFileManager>()
        whenever(sourceFileManager.getFiles(listOf("Shared.kt"))).thenReturn(listOf(sharedFile))

        val orders = listOf(
            linkedMapOf(inactiveMod.name to inactiveMod, activeMod.name to activeMod, common.name to common, app.name to app),
            linkedMapOf(activeMod.name to activeMod, inactiveMod.name to inactiveMod, common.name to common, app.name to app),
        )
        orders.forEachIndexed { index, moduleInfos ->
            val result = newAnalyzer(generator, sourceFileManager).getRecompileFiles(
                stagingFiles = listOf(CompileOutput(CompileOutput.Type.Dex, coreDex, stagingRoot, relativeModule = common)),
                compiledFiles = listOf(ChangedFile(CompileFile.Type.Kotlin, commonCore, common.sourceDirs.first(), common)),
                moduleInfos = moduleInfos,
                isMinified = false,
                isCompilingEffectedSourceFiles = false,
                classObfuscator = null,
                activeRootModules = listOf(app),
            )
            assertEquals(listOf(sharedFile), result.effectedSourceFiles, "Failed for module map order $index")
        }
    }

    @Test
    fun `getRecompileFiles merges fallback trigger modules when effectedByClasses contains unmapped trigger`() {
        val projectDir = temporaryFolder.newFolder("partial-trigger-mapping")
        val common = testModule(projectDir, "common", gradleModuleName = "common")
        val modA = testModule(projectDir, "mod_a", deps = listOf("common"), gradleModuleName = "mod_a")
        val modB = testModule(projectDir, "mod_b", deps = listOf("common"), gradleModuleName = "mod_b")
        val app = testModule(
            projectDir,
            "app",
            type = ModuleInfo.Type.Application,
            deps = listOf("mod_a", "mod_b", "common"),
            runtimeDeps = listOf("mod_a", "mod_b", "common"),
            gradleModuleName = "app",
        )
        val moduleInfos = listOf(app, modA, modB, common).associateBy { it.name }

        val modASrc = createSourceFile(modA, "com/example/a/A.kt")
        val commonSrc = createSourceFile(common, "com/example/common/Core.kt")
        val modACaller = createSourceFile(modA, "com/example/caller/Caller.kt")
        val modBCaller = createSourceFile(modB, "com/example/caller/Caller.kt")

        val stagingRoot = temporaryFolder.newFolder("staging-partial-trigger")
        val modADex = File(stagingRoot, "com/example/a/A.dex").apply {
            parentFile.mkdirs()
            writeBytes(byteArrayOf(1))
        }
        // Unmapped dex without relativeModule (e.g. _jugg_fix or R.dex)
        val unmappedDex = File(stagingRoot, "com/example/common/Core_jugg_fix.dex").apply {
            parentFile.mkdirs()
            writeBytes(byteArrayOf(1))
        }
        val generator = mockDeployDataGeneratorWithEffect(
            EffectedClassNode(
                className = "Lcom/example/caller/Caller;",
                sourceFileName = "Caller.kt",
                effectedByClasses = listOf("Lcom/example/a/A;", "Lcom/example/common/Core_jugg_fix;"),
                effectedType = EffectedClassNode.EffectedType.SOURCE,
            ),
        )
        val sourceFileManager = mock<SourceFileManager>()
        whenever(sourceFileManager.getFiles(listOf("Caller.kt"))).thenReturn(listOf(modACaller, modBCaller))

        val result = newAnalyzer(generator, sourceFileManager).getRecompileFiles(
            stagingFiles = listOf(
                CompileOutput(CompileOutput.Type.Dex, modADex, stagingRoot, relativeModule = modA),
                CompileOutput(CompileOutput.Type.Dex, unmappedDex, stagingRoot, relativeModule = null),
            ),
            compiledFiles = listOf(
                ChangedFile(CompileFile.Type.Kotlin, modASrc, modA.sourceDirs.first(), modA),
                ChangedFile(CompileFile.Type.Kotlin, commonSrc, common.sourceDirs.first(), common),
            ),
            moduleInfos = moduleInfos,
            isMinified = false,
            isCompilingEffectedSourceFiles = false,
            classObfuscator = null,
            activeRootModules = listOf(app),
        )

        assertEquals(listOf(modACaller, modBCaller), result.effectedSourceFiles)
    }

    @Test
    fun `getRecompileFiles does not warn missing source when candidates are only filtered out by module scope`() {
        val projectDir = temporaryFolder.newFolder("filtered-no-missing-warn")
        val common = testModule(projectDir, "common", gradleModuleName = "common")
        val staleIdeCn = testModule(projectDir, "stale_ide_cn", deps = listOf("common"), gradleModuleName = null)
        val app = testModule(
            projectDir,
            "app",
            type = ModuleInfo.Type.Application,
            deps = listOf("common"),
            runtimeDeps = listOf("common"),
            gradleModuleName = "app",
        )
        val moduleInfos = listOf(app, common, staleIdeCn).associateBy { it.name }

        val commonCore = createSourceFile(common, "com/example/common/Core.kt")
        val staleAarCollision = createSourceFile(staleIdeCn, "com/example/aar/AarOnly.kt")

        val stagingRoot = temporaryFolder.newFolder("staging-no-warn")
        val coreDex = File(stagingRoot, "com/example/common/Core.dex").apply {
            parentFile.mkdirs()
            writeBytes(byteArrayOf(1))
        }
        val generator = mockDeployDataGeneratorWithEffect(
            EffectedClassNode(
                className = "Lcom/example/aar/AarOnly;",
                sourceFileName = "AarOnly.kt",
                effectedByClasses = listOf("Lcom/example/common/Core;"),
                effectedType = EffectedClassNode.EffectedType.SOURCE,
            ),
        )
        val sourceFileManager = mock<SourceFileManager>()
        whenever(sourceFileManager.getFiles(listOf("AarOnly.kt"))).thenReturn(listOf(staleAarCollision))
        val logger = mock<Logger>()

        val result = CompileEffectAnalyzer(
            pathManager = mock<JuggPathManager>(),
            deployDataGenerator = generator,
            sourceFileManager = sourceFileManager,
            logger = logger,
        ).getRecompileFiles(
            stagingFiles = listOf(CompileOutput(CompileOutput.Type.Dex, coreDex, stagingRoot, relativeModule = common)),
            compiledFiles = listOf(ChangedFile(CompileFile.Type.Kotlin, commonCore, common.sourceDirs.first(), common)),
            moduleInfos = moduleInfos,
            isMinified = false,
            isCompilingEffectedSourceFiles = false,
            classObfuscator = null,
            activeRootModules = listOf(app),
        )

        assertEquals(emptyList(), result.effectedSourceFiles)
        verify(logger, org.mockito.kotlin.never()).warn(any<String>())
    }

    @Test
    fun `getRecompileFiles uses declared package to keep active custom-dir kotlin file over mismatched package-dir file`() {
        val projectDir = temporaryFolder.newFolder("same-scope-package-decl")
        val common = testModule(projectDir, "common", gradleModuleName = "common")
        val modA = testModule(projectDir, "mod_a", deps = listOf("common"), gradleModuleName = "mod_a")
        val modB = testModule(projectDir, "mod_b", deps = listOf("common"), gradleModuleName = "mod_b")
        val app = testModule(
            projectDir,
            "app",
            type = ModuleInfo.Type.Application,
            deps = listOf("mod_a", "mod_b", "common"),
            runtimeDeps = listOf("mod_a", "mod_b", "common"),
            gradleModuleName = "app",
        )
        val moduleInfos = listOf(app, modA, modB, common).associateBy { it.name }

        val commonCore = createSourceFile(common, "com/example/common/Core.kt")
        val modACustomFoo = createSourceFile(modA, "custom/Foo.kt").apply {
            writeText(
                """
                /* header comment */
                @file:JvmName("CustomFoo")
                package com.example.p

                class Foo
                """.trimIndent(),
            )
        }
        val modBMismatchedDirFoo = createSourceFile(modB, "com/example/p/Foo.kt").apply {
            writeText(
                """
                // Placed under com/example/p but actually declares com.example.q
                package com.example.q

                class Foo
                """.trimIndent(),
            )
        }

        val stagingRoot = temporaryFolder.newFolder("staging-same-scope-decl")
        val coreDex = File(stagingRoot, "com/example/common/Core.dex").apply {
            parentFile.mkdirs()
            writeBytes(byteArrayOf(1))
        }
        val generator = mockDeployDataGeneratorWithEffect(
            EffectedClassNode(
                className = "Lcom/example/p/Foo;",
                sourceFileName = "Foo.kt",
                effectedByClasses = listOf("Lcom/example/common/Core;"),
                effectedType = EffectedClassNode.EffectedType.SOURCE,
            ),
        )
        val sourceFileManager = mock<SourceFileManager>()
        whenever(sourceFileManager.getFiles(listOf("Foo.kt"))).thenReturn(
            listOf(modBMismatchedDirFoo, modACustomFoo),
        )

        val result = newAnalyzer(generator, sourceFileManager).getRecompileFiles(
            stagingFiles = listOf(CompileOutput(CompileOutput.Type.Dex, coreDex, stagingRoot, relativeModule = common)),
            compiledFiles = listOf(ChangedFile(CompileFile.Type.Kotlin, commonCore, common.sourceDirs.first(), common)),
            moduleInfos = moduleInfos,
            isMinified = false,
            isCompilingEffectedSourceFiles = false,
            classObfuscator = null,
            activeRootModules = listOf(app),
        )

        assertEquals(listOf(modACustomFoo), result.effectedSourceFiles)
    }

    @Test
    fun `getRecompileFiles keeps all module-scoped candidates when declared packages match no unmapped class`() {
        val projectDir = temporaryFolder.newFolder("unmapped-obf-pkg")
        val common = testModule(projectDir, "common", gradleModuleName = "common")
        val modA = testModule(projectDir, "mod_a", deps = listOf("common"), gradleModuleName = "mod_a")
        val modB = testModule(projectDir, "mod_b", deps = listOf("common"), gradleModuleName = "mod_b")
        val app = testModule(
            projectDir,
            "app",
            type = ModuleInfo.Type.Application,
            deps = listOf("mod_a", "mod_b", "common"),
            runtimeDeps = listOf("mod_a", "mod_b", "common"),
            gradleModuleName = "app",
        )
        val moduleInfos = listOf(app, modA, modB, common).associateBy { it.name }

        val commonCore = createSourceFile(common, "com/example/common/Core.kt")
        val modAFoo = createSourceFile(modA, "com/example/real/Foo.kt").apply {
            writeText("package com.example.real\nclass Foo")
        }
        val modBFoo = createSourceFile(modB, "com/example/other/Foo.kt").apply {
            writeText("package com.example.other\nclass Foo")
        }

        val stagingRoot = temporaryFolder.newFolder("staging-unmapped-obf")
        val coreDex = File(stagingRoot, "com/example/common/Core.dex").apply {
            parentFile.mkdirs()
            writeBytes(byteArrayOf(1))
        }
        val generator = mockDeployDataGeneratorWithEffect(
            EffectedClassNode(
                className = "La/b/Foo;",
                sourceFileName = "Foo.kt",
                effectedByClasses = listOf("Lcom/example/common/Core;"),
                effectedType = EffectedClassNode.EffectedType.SOURCE,
            ),
        )
        val sourceFileManager = mock<SourceFileManager>()
        whenever(sourceFileManager.getFiles(listOf("Foo.kt"))).thenReturn(listOf(modAFoo, modBFoo))

        val result = newAnalyzer(generator, sourceFileManager).getRecompileFiles(
            stagingFiles = listOf(CompileOutput(CompileOutput.Type.Dex, coreDex, stagingRoot, relativeModule = common)),
            compiledFiles = listOf(ChangedFile(CompileFile.Type.Kotlin, commonCore, common.sourceDirs.first(), common)),
            moduleInfos = moduleInfos,
            isMinified = false,
            isCompilingEffectedSourceFiles = false,
            classObfuscator = null,
            activeRootModules = listOf(app),
        )

        assertEquals(listOf(modAFoo, modBFoo), result.effectedSourceFiles)
    }

    private fun testModule(
        projectDir: File,
        name: String,
        type: ModuleInfo.Type = ModuleInfo.Type.Library,
        deps: List<String> = emptyList(),
        runtimeDeps: List<String>? = null,
        gradleModuleName: String? = name,
    ): ModuleInfo {
        val moduleRoot = File(projectDir, name).apply { mkdirs() }
        val srcDir = File(moduleRoot, "src/main/java").apply { mkdirs() }
        return ModuleInfo.virtualModule.copy(
            name = name,
            moduleType = type,
            moduleRootDir = moduleRoot,
            projectRootDir = projectDir,
            sourceDirs = listOf(srcDir),
            moduleDependencies = deps.map { ModuleDependency(it) },
            runtimeModuleDependencies = runtimeDeps?.map { ModuleDependency(it) },
            gradleModuleName = gradleModuleName,
        )
    }

    private fun createSourceFile(module: ModuleInfo, relativePath: String): File {
        return File(module.sourceDirs.first(), relativePath).apply {
            parentFile.mkdirs()
            writeText("// $relativePath")
        }
    }

    private fun mockDeployDataGeneratorWithEffect(vararg nodes: EffectedClassNode): DeployDataGenerator {
        val generator = mock<DeployDataGenerator>()
        whenever(
            generator.buildDeployData(
                items = any(),
                isWarmUp = any(),
                isNeedCheckRecompile = any(),
                isNeedCheckRecompileMinifyRemovedClass = any(),
                isCompilingEffectedSourceFiles = any(),
                constRefChangedSourcePaths = any(),
            ),
        ).thenReturn(emptyDeployData().copy(effectedClassNodes = nodes.toList()))
        return generator
    }

    private fun newAnalyzer(
        deployDataGenerator: DeployDataGenerator,
        sourceFileManager: SourceFileManager = mock<SourceFileManager>(),
    ): CompileEffectAnalyzer {
        return CompileEffectAnalyzer(
            pathManager = mock<JuggPathManager>(),
            deployDataGenerator = deployDataGenerator,
            sourceFileManager = sourceFileManager,
            logger = mock<Logger>(),
        )
    }

    private fun mockDeployDataGenerator(): DeployDataGenerator {
        val deployDataGenerator = mock<DeployDataGenerator>()
        whenever(
            deployDataGenerator.buildDeployData(
                items = any(),
                isWarmUp = any(),
                isNeedCheckRecompile = any(),
                isNeedCheckRecompileMinifyRemovedClass = any(),
                isCompilingEffectedSourceFiles = any(),
                constRefChangedSourcePaths = any(),
            )
        ).thenReturn(emptyDeployData())
        return deployDataGenerator
    }

    private fun emptyDeployData(): JuggDeployData {
        return JuggDeployData(
            apks = emptyList(),
            newClasses = emptyList(),
            hotFixModifiedClasses = emptyList(),
            hotReloadModifiedClasses = emptyList(),
            effectedClassNodes = emptyList(),
            overlays = emptyList(),
            parsedDex = ParsedDex.EMPTY,
            isFullRes = false,
            isWarmUp = false,
        )
    }
}
