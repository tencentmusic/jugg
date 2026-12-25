package com.sickworm.intellij.jugg.ai.mcp.probe

import com.intellij.openapi.diagnostic.Logger
import com.sickworm.intellij.jugg.compiler.CompileError
import com.sickworm.intellij.jugg.compiler.CompileFile
import com.sickworm.intellij.jugg.compiler.CompileStatusHolder
import com.sickworm.intellij.jugg.compiler.CompileTask
import com.sickworm.intellij.jugg.compiler.ICompileContext
import com.sickworm.intellij.jugg.compiler.Result
import com.sickworm.intellij.jugg.compiler.source.JavaCompilerInvoker
import com.sickworm.intellij.jugg.project.info.LibraryDependency
import com.sickworm.intellij.jugg.project.info.ModuleBuildPathInfo
import com.sickworm.intellij.jugg.project.info.ModuleInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mockito.Mockito
import java.io.File

class RuntimeProbeCompilerTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val compiler = RuntimeProbeCompiler(Logger.getInstance("RuntimeProbeCompilerTest"))

    @Test
    fun `wrapSnippet supports kotlin expression body and remaps error lines`() {
        val wrapped = compiler.wrapSnippet(
            probeId = "abc123",
            code = "val a = 1\nmissingSymbol()",
            language = RuntimeProbeCompiler.Language.KOTLIN,
            imports = listOf("import android.view.View;", "android.widget.TextView"),
        )

        assertEquals("com.sickworm.intellij.jugg.probe.generated.JuggProbe_abc123", wrapped.className)
        assertTrue(wrapped.sourceText.contains("import android.view.View"))
        assertTrue(wrapped.sourceText.contains("import android.widget.TextView"))
        assertTrue(wrapped.sourceText.contains("return kotlin.run {"))

        val fakeFile = CompileFile(
            type = CompileFile.Type.Kotlin,
            file = File("/tmp/JuggProbe_abc123.kt"),
            baseDir = File("/tmp"),
            module = ModuleInfo.virtualModule,
        )
        val rawLine = wrapped.headerLines + 2L
        val diagnostics = compiler.extractMappedDiagnostics(
            details = listOf(
                Result.failure(
                    CompileError(
                        fakeFile,
                        listOf(rawLine to "JuggProbe_abc123.kt:$rawLine:5: error: unresolved reference: missingSymbol"),
                    )
                )
            ),
            headerLines = wrapped.headerLines,
            sourceFileName = "JuggProbe_abc123.kt",
        )

        assertEquals(1, diagnostics.size)
        assertTrue(diagnostics[0].contains("line 2:"))
        assertTrue(diagnostics[0].contains("snippet:2:5"))
    }

    @Test(expected = IllegalArgumentException::class)
    fun `wrapSnippet rejects malformed import`() {
        compiler.wrapSnippet(
            probeId = "bad",
            code = "null",
            language = RuntimeProbeCompiler.Language.KOTLIN,
            imports = listOf("android.view.View\nSystem.exit(1)"),
        )
    }

    @Test
    fun `buildMergedClasspath prioritizes app keeps single R jar excludes androidTest and adds cross-module friends`() {
        val root = tempFolder.newFolder("proj")
        val appDir = File(root, "app").apply { mkdirs() }
        val featureDir = File(root, "feature_pay").apply { mkdirs() }
        val libDir = File(root, "lib_core").apply { mkdirs() }
        val jvmLibDir = File(root, "lib_jvm").apply { mkdirs() }
        val kmpLibDir = File(root, "lib_kmp").apply { mkdirs() }
        val testDir = File(root, "app_test").apply { mkdirs() }
        val tempDir = File(root, "temp_mod").apply { mkdirs() }

        val appBuild = ModuleBuildPathInfo(root, appDir, "debug", buildDirRelativePath = "app/build")
        val featureBuild = ModuleBuildPathInfo(root, featureDir, "debug", buildDirRelativePath = "feature_pay/build")
        val libBuild = ModuleBuildPathInfo(root, libDir, "debug", buildDirRelativePath = "lib_core/build")
        val jvmLibBuild = ModuleBuildPathInfo(root, jvmLibDir, "main", buildDirRelativePath = "lib_jvm/build")
        val kmpLibBuild = ModuleBuildPathInfo(root, kmpLibDir, "jvm", buildDirRelativePath = "lib_kmp/build")
        val testBuild = ModuleBuildPathInfo(root, testDir, "debugAndroidTest", buildDirRelativePath = "app_test/build")
        val tempBuild = ModuleBuildPathInfo(root, tempDir, "debug", buildDirRelativePath = "temp_mod/build")

        val appKotlin = appBuild.kotlinClassPath.apply { mkdirs() }
        val featureKotlin = featureBuild.kotlinClassPath.apply { mkdirs() }
        val libKotlin = libBuild.kotlinClassPath.apply { mkdirs() }
        val jvmLibKotlin = File(jvmLibDir, "build/classes/kotlin/main").apply { mkdirs() }
        val kmpLibKotlin = File(kmpLibDir, "build/classes/kotlin/jvm/main").apply { mkdirs() }
        val testKotlin = testBuild.kotlinClassPath.apply { mkdirs() }

        val appR = File(appDir, "build/intermediates/compile_and_runtime_not_namespaced_r_class_jar/debug/R.jar")
            .apply { parentFile.mkdirs(); writeBytes(byteArrayOf(1)) }
        val libR = File(libDir, "build/intermediates/compile_r_class_jar/debug/R.jar")
            .apply { parentFile.mkdirs(); writeBytes(byteArrayOf(2)) }
        val testR = File(testDir, "build/intermediates/compile_and_runtime_not_namespaced_r_class_jar/debugAndroidTest/R.jar")
            .apply { parentFile.mkdirs(); writeBytes(byteArrayOf(6)) }
        val featureLibJar = File(root, "libs/feature_only.jar").apply { parentFile.mkdirs(); writeBytes(byteArrayOf(3)) }
        val testLibJar = File(root, "libs/espresso_only.jar").apply { parentFile.mkdirs(); writeBytes(byteArrayOf(4)) }
        val probeApiJar = File(root, "jugg-probe-api.jar").apply { writeBytes(byteArrayOf(5)) }

        val appModule = ModuleInfo.virtualModule.copy(
            name = "app",
            moduleType = ModuleInfo.Type.Application,
            projectRootDir = root,
            moduleRootDir = appDir,
            buildPathInfo = appBuild,
        )
        val featureModule = ModuleInfo.virtualModule.copy(
            name = "feature_pay",
            moduleType = ModuleInfo.Type.DynamicFeature,
            projectRootDir = root,
            moduleRootDir = featureDir,
            buildPathInfo = featureBuild,
            libraryDependencies = listOf(LibraryDependency("feature_only", featureLibJar)),
        )
        val libModule = ModuleInfo.virtualModule.copy(
            name = "lib_core",
            moduleType = ModuleInfo.Type.Library,
            projectRootDir = root,
            moduleRootDir = libDir,
            buildPathInfo = libBuild,
            libraryDependencies = listOf(LibraryDependency("lib_r", libR)),
        )
        val jvmLibModule = ModuleInfo.virtualModule.copy(
            name = "lib_jvm",
            moduleType = ModuleInfo.Type.JavaLibrary,
            projectRootDir = root,
            moduleRootDir = jvmLibDir,
            buildPathInfo = jvmLibBuild,
        )
        val kmpLibModule = ModuleInfo.virtualModule.copy(
            name = "lib_kmp",
            moduleType = ModuleInfo.Type.JavaLibrary,
            projectRootDir = root,
            moduleRootDir = kmpLibDir,
            buildPathInfo = kmpLibBuild,
        )
        val androidTestModule = ModuleInfo.virtualModule.copy(
            name = "app.androidTest",
            moduleType = ModuleInfo.Type.Library,
            projectRootDir = root,
            moduleRootDir = testDir,
            buildPathInfo = testBuild,
            instrumentationTargetPackage = "com.example.app",
            libraryDependencies = listOf(LibraryDependency("espresso_only", testLibJar)),
        )
        val tempModule = ModuleInfo.virtualModule.copy(
            name = "temp_module",
            projectRootDir = root,
            moduleRootDir = tempDir,
            buildPathInfo = tempBuild,
        )

        val context = Mockito.mock(ICompileContext::class.java)
        val task = CompileTask(emptyList(), File(root, "out"), CompileStatusHolder.DEFAULT)
        Mockito.`when`(context.applicationModule).thenReturn(appModule)
        Mockito.`when`(context.tempModule).thenReturn(tempModule)
        Mockito.`when`(context.dynamicFeatureModules).thenReturn(listOf(featureModule))
        Mockito.`when`(context.modules).thenReturn(
            linkedMapOf(
                appModule.name to appModule,
                featureModule.name to featureModule,
                libModule.name to libModule,
                jvmLibModule.name to jvmLibModule,
                kmpLibModule.name to kmpLibModule,
                androidTestModule.name to androidTestModule,
            )
        )
        Mockito.`when`(context.getModuleDependencies(appModule, task)).thenReturn(
            listOf("/sdk/android.jar", appKotlin.absolutePath, appR.absolutePath, testR.absolutePath)
        )

        val merged = compiler.buildMergedClasspath(context, appModule, task, probeApiJar)

        assertEquals(appModule, merged.anchorModule)
        assertTrue(merged.classpath.indexOf(appR.absolutePath) >= 0)
        assertTrue(merged.classpath.indexOf(appKotlin.absolutePath) < merged.classpath.indexOf(featureKotlin.absolutePath))
        assertTrue(merged.classpath.contains(featureKotlin.absolutePath))
        assertTrue(merged.classpath.contains(featureLibJar.absolutePath))
        assertTrue(merged.classpath.contains(libKotlin.absolutePath))
        assertTrue(merged.classpath.contains(jvmLibKotlin.absolutePath))
        assertTrue(merged.classpath.contains(kmpLibKotlin.absolutePath))
        assertTrue(merged.classpath.contains(probeApiJar.absolutePath))
        assertFalse("Extra module R.jar must not be merged", merged.classpath.contains(libR.absolutePath))
        assertFalse("androidTest R.jar must be filtered from anchor dependencies", merged.classpath.contains(testR.absolutePath))
        assertFalse("androidTest classes must be excluded", merged.classpath.contains(testKotlin.absolutePath))
        assertFalse("androidTest libraries must be excluded", merged.classpath.contains(testLibJar.absolutePath))

        assertEquals(
            listOf(
                appKotlin.absolutePath,
                featureKotlin.absolutePath,
                libKotlin.absolutePath,
                jvmLibKotlin.absolutePath,
                kmpLibKotlin.absolutePath,
            ),
            merged.friendPaths,
        )
        assertFalse(merged.friendPaths.contains(testKotlin.absolutePath))
    }

    @Test
    fun `filterD8Classpath excludes androidJar aar and missing entries while keeping dirs jars and zips`() {
        val root = tempFolder.newFolder("d8cp")
        val androidJar = File(root, "android.jar").apply { writeBytes(byteArrayOf(1)) }
        val classesDir = File(root, "classes").apply { mkdirs() }
        val depJar = File(root, "dep.jar").apply { writeBytes(byteArrayOf(2)) }
        val depZip = File(root, "dep.zip").apply { writeBytes(byteArrayOf(3)) }
        val rawAar = File(root, "lib.aar").apply { writeBytes(byteArrayOf(4)) }
        val missingJar = File(root, "missing.jar")

        val filtered = compiler.filterD8Classpath(
            listOf(
                androidJar.absolutePath,
                classesDir.absolutePath,
                depJar.absolutePath,
                depZip.absolutePath,
                rawAar.absolutePath,
                missingJar.absolutePath,
            ),
            androidJar,
        )

        assertEquals(listOf(classesDir.absolutePath, depJar.absolutePath, depZip.absolutePath), filtered)
    }

    @Test
    fun `java isolated compilation keeps module javaClassPath untouched`() {
        val root = tempFolder.newFolder("java_isolated")
        val appDir = File(root, "app").apply { mkdirs() }
        val buildInfo = ModuleBuildPathInfo(root, appDir, "debug", buildDirRelativePath = "app/build")
        val module = ModuleInfo.virtualModule.copy(
            name = "app",
            moduleType = ModuleInfo.Type.JavaLibrary,
            projectRootDir = root,
            moduleRootDir = appDir,
            buildPathInfo = buildInfo,
        )
        val srcDir = File(root, "probe/src").apply { mkdirs() }
        val outDir = File(root, "probe/classes").apply { mkdirs() }
        val javaFile = File(srcDir, "IsolatedProbe.java").apply {
            writeText("package probe;\npublic final class IsolatedProbe { public int value() { return 42; } }\n")
        }
        val task = CompileTask(
            files = listOf(CompileFile(CompileFile.Type.Java, javaFile, srcDir, module)),
            outputDir = outDir,
            compileStatusHolder = CompileStatusHolder.DEFAULT,
        )
        val context = Mockito.mock(ICompileContext::class.java)
        val invoker = JavaCompilerInvoker()

        val result = invoker.compile(
            context = context,
            module = module,
            task = task,
            logger = Logger.getInstance("RuntimeProbeCompilerTest"),
            options = JavaCompilerInvoker.Options(
                isEnableApt = false,
                dependencies = listOf(outDir.absolutePath),
                copyOutputsToModule = false,
            ),
        )

        assertTrue(result.isAllSuccess)
        assertTrue(File(outDir, "probe/IsolatedProbe.class").isFile)
        val baselineClasses = buildInfo.javaClassPath.walkTopDown().filter { it.isFile }.toList()
        assertTrue("Isolated Java compilation must not pollute module javaClassPath: $baselineClasses", baselineClasses.isEmpty())
    }
}
