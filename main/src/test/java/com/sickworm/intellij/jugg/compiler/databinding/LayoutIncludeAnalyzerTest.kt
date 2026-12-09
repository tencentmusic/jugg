package com.sickworm.intellij.jugg.compiler.databinding

import com.sickworm.intellij.jugg.apk.ApkInfo
import com.sickworm.intellij.jugg.compiler.CompileFile
import com.sickworm.intellij.jugg.mock.SimpleCompileContext
import com.sickworm.intellij.jugg.mock.TestGlobal
import com.sickworm.intellij.jugg.project.info.ModuleBuildPathInfo
import com.sickworm.intellij.jugg.project.info.ModuleDependency
import com.sickworm.intellij.jugg.project.info.ModuleInfo
import org.junit.After
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files
import kotlin.test.assertEquals

class LayoutIncludeAnalyzerTest {

    private lateinit var testRoot: File

    @Before
    fun setUp() {
        testRoot = Files.createTempDirectory("layout_include_analyzer_test").toFile()
    }

    @After
    fun tearDown() {
        testRoot.deleteRecursively()
    }

    @Test
    fun findAllIncludePath_shouldMatchExactAndQualifiedLayoutInfoNamesOnly() {
        val appModule = createModule("app", File(testRoot, "app"))
        val context = createContext(appModule)
        val argsManager = DataBindingArgsManager(context, appModule)
        val layoutInfoDir = argsManager.backupDataBindingLayoutXmlDir.apply { mkdirs() }

        writeLayoutInfo(layoutInfoDir, "root-layout.xml", includes = listOf("foo"))
        writeLayoutInfo(layoutInfoDir, "foo-layout.xml")
        writeLayoutInfo(layoutInfoDir, "foo-layout-land.xml")
        writeLayoutInfo(layoutInfoDir, "foo_bar-layout.xml")
        writeLayoutInfo(layoutInfoDir, "foo2-layout.xml")

        val rootResDir = File(appModule.moduleRootDir, "src/main/res")
        val rootLayoutFile = File(rootResDir, "layout/root.xml").apply {
            parentFile.mkdirs()
            writeText("<layout/>")
        }

        val result = LayoutIncludeAnalyzer(argsManager, TestGlobal.logger).findAllIncludePath(
            listOf(CompileFile(CompileFile.Type.Resource, rootLayoutFile, rootResDir, appModule))
        )

        assertEquals(
            setOf("foo-layout.xml", "foo-layout-land.xml"),
            result.map { it.name }.toSet(),
        )
    }

    @Test
    fun findAllIncludePath_shouldNotFollowPrefixCollidingIncludesInSameModule() {
        val appModule = createModule("app", File(testRoot, "app"))
        val context = createContext(appModule)
        val argsManager = DataBindingArgsManager(context, appModule)
        val layoutInfoDir = argsManager.backupDataBindingLayoutXmlDir.apply { mkdirs() }

        writeLayoutInfo(layoutInfoDir, "root-layout.xml", includes = listOf("foo"))
        writeLayoutInfo(layoutInfoDir, "foo-layout.xml")
        writeLayoutInfo(layoutInfoDir, "foo-layout-land.xml")
        writeLayoutInfo(layoutInfoDir, "foo_bar-layout.xml", includes = listOf("unrelated"))
        writeLayoutInfo(layoutInfoDir, "unrelated-layout.xml")

        val rootResDir = File(appModule.moduleRootDir, "src/main/res")
        val rootLayoutFile = File(rootResDir, "layout/root.xml").apply {
            parentFile.mkdirs()
            writeText("<layout/>")
        }

        val result = LayoutIncludeAnalyzer(argsManager, TestGlobal.logger).findAllIncludePath(
            listOf(CompileFile(CompileFile.Type.Resource, rootLayoutFile, rootResDir, appModule))
        )

        assertEquals(
            setOf("foo-layout.xml", "foo-layout-land.xml"),
            result.map { it.name }.toSet(),
        )
    }

    @Test
    fun findAllIncludePath_shouldNotMatchPrefixCollidingLayoutsAcrossModules() {
        val libModule = createModule("lib", File(testRoot, "lib"))
        val appModule = createModule(
            name = "app",
            moduleRootDir = File(testRoot, "app"),
            moduleDependencies = listOf(ModuleDependency("lib")),
        )
        val context = createContext(appModule, libModule)
        val appArgsManager = DataBindingArgsManager(context, appModule)

        val appBackupDir = appArgsManager.backupDataBindingLayoutXmlDir.apply { mkdirs() }
        writeLayoutInfo(appBackupDir, "root-layout.xml", includes = listOf("foo"))
        writeLayoutInfo(appBackupDir, "foo_bar-layout.xml", includes = listOf("unrelated_app"))
        writeLayoutInfo(appBackupDir, "unrelated_app-layout.xml")

        val libLayoutInfoDir = File(libModule.buildPathInfo.libraryDataBindingIntoTypeDir, "out").apply { mkdirs() }
        writeLayoutInfo(libLayoutInfoDir, "foo-layout.xml")
        writeLayoutInfo(libLayoutInfoDir, "foo-layout-land.xml")
        writeLayoutInfo(libLayoutInfoDir, "foo_bar-layout.xml", includes = listOf("unrelated_lib"))
        writeLayoutInfo(libLayoutInfoDir, "unrelated_lib-layout.xml")
        // Ensure libArgsManager sees the created Gradle layout-info directory.
        val refreshedLibArgsManager = DataBindingArgsManager(context, libModule)
        assertEquals(libLayoutInfoDir.canonicalFile, refreshedLibArgsManager.gradleDataBindingLayoutXmlDir.canonicalFile)

        val rootResDir = File(appModule.moduleRootDir, "src/main/res")
        val rootLayoutFile = File(rootResDir, "layout/root.xml").apply {
            parentFile.mkdirs()
            writeText("<layout/>")
        }

        val result = LayoutIncludeAnalyzer(appArgsManager, TestGlobal.logger).findAllIncludePath(
            listOf(CompileFile(CompileFile.Type.Resource, rootLayoutFile, rootResDir, appModule))
        )

        assertEquals(
            setOf("foo-layout.xml", "foo-layout-land.xml"),
            result.map { it.name }.toSet(),
        )
    }

    private fun writeLayoutInfo(dir: File, fileName: String, includes: List<String> = emptyList()) {
        val targets = includes.joinToString("\n") { includeName ->
            """        <Target include="$includeName"/>"""
        }
        File(dir, fileName).writeText(
            """
            <?xml version="1.0" encoding="utf-8" standalone="yes"?>
            <Layout directory="layout" filePath="res/layout/$fileName" isBindingData="true" isMerge="false">
                <Targets>
            $targets
                </Targets>
            </Layout>
            """.trimIndent()
        )
    }

    private fun createContext(vararg modules: ModuleInfo): SimpleCompileContext {
        val moduleMap = linkedMapOf<String, ModuleInfo>()
        modules.forEach { moduleMap[it.name] = it }
        return SimpleCompileContext(
            logger = TestGlobal.logger,
            tempCompileDir = File(testRoot, "compiled"),
            tempModuleDir = File(testRoot, "temp_module"),
            androidHome = File(testRoot, "sdk"),
            androidJar = File(testRoot, "sdk/platforms/android-30/android.jar"),
            modules = moduleMap,
            apkInfos = listOf(ApkInfo(File(testRoot, "app.apk"), "com.example.app")),
            projectDir = testRoot,
            incrementalDataDir = File(testRoot, "incremental"),
            deployedFiles = mutableListOf(),
        )
    }

    private fun createModule(
        name: String,
        moduleRootDir: File,
        moduleDependencies: List<ModuleDependency> = emptyList(),
    ): ModuleInfo {
        return ModuleInfo.virtualModule.copy(
            name = name,
            moduleType = if (name == "app") ModuleInfo.Type.Application else ModuleInfo.Type.Library,
            projectRootDir = testRoot,
            moduleRootDir = moduleRootDir,
            buildVariant = "debug",
            buildPathInfo = ModuleBuildPathInfo(testRoot, moduleRootDir, "debug", buildDirRelativePath = ""),
            moduleDependencies = moduleDependencies,
        )
    }
}
