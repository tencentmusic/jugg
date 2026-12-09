package com.sickworm.intellij.jugg.compiler

import com.sickworm.intellij.jugg.apk.ApkInfo
import com.sickworm.intellij.jugg.ModuleApkBelongs
import com.sickworm.intellij.jugg.apk.ApkFileUnit
import com.sickworm.intellij.jugg.mock.SimpleCompileContext
import com.sickworm.intellij.jugg.mock.TestGlobal
import com.sickworm.intellij.jugg.project.info.ModuleBuildPathInfo
import com.sickworm.intellij.jugg.project.info.ModuleDependency
import com.sickworm.intellij.jugg.project.info.ModuleInfo
import org.junit.Before
import org.junit.Test
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class BaseCompilerTest {

    private lateinit var testRoot: File

    @Before
    fun setUp() {
        testRoot = File(TestGlobal.buildDir, "base_compiler_test")
        testRoot.deleteRecursively()
        testRoot.mkdirs()
    }

    @Test
    fun compile_shouldKeepModulesSeparateWhenTheyShareModuleRootDir() {
        val moduleRoot = File(testRoot, "app")
        val appModule = createModule("app", moduleRoot, "debug")
        val androidTestModule = createModule(
            name = "app.androidTest",
            moduleRootDir = moduleRoot,
            buildVariant = "debugAndroidTest",
            moduleDependencies = listOf(ModuleDependency("app")),
            instrumentationTargetPackage = "com.example.myapplication",
        )
        val context = createContext(appModule, androidTestModule)
        val compiler = RecordingCompiler(context)

        val appSourceDir = File(moduleRoot, "src/main/java").apply { mkdirs() }
        val androidTestSourceDir = File(moduleRoot, "src/androidTest/java").apply { mkdirs() }
        val appFile = File(appSourceDir, "AppFile.kt").apply { writeText("class AppFile") }
        val androidTestFile = File(androidTestSourceDir, "AndroidTestFile.kt").apply { writeText("class AndroidTestFile") }

        val task = CompileTask(
            files = listOf(
                CompileFile(CompileFile.Type.Kotlin, appFile, appSourceDir, appModule),
                CompileFile(CompileFile.Type.Kotlin, androidTestFile, androidTestSourceDir, androidTestModule),
            ),
            outputDir = File(testRoot, "staging"),
            compileStatusHolder = CompileStatusHolder.DEFAULT,
        )

        compiler.compile(task)

        assertEquals(
            listOf(
                "app" to listOf("AppFile.kt"),
                "app.androidTest" to listOf("AndroidTestFile.kt"),
            ),
            compiler.moduleCompileRecords,
        )
    }

    @Test
    fun compile_shouldCompileAndroidTestModulesAfterNonTestModules() {
        val moduleRoot = File(testRoot, "app")
        val libraryRoot = File(testRoot, "library")
        val libraryModule = createModule("library", libraryRoot, "debug")
        val appModule = createModule("app", moduleRoot, "debug", moduleDependencies = listOf(ModuleDependency("library")))
        val androidTestModule = createModule(
            name = "app.androidTest",
            moduleRootDir = moduleRoot,
            buildVariant = "debugAndroidTest",
            moduleDependencies = listOf(ModuleDependency("app")),
            instrumentationTargetPackage = "com.example.myapplication",
        )
        val context = createContext(libraryModule, appModule, androidTestModule)
        val compiler = RecordingCompiler(context)

        val librarySourceDir = File(libraryRoot, "src/main/java").apply { mkdirs() }
        val appSourceDir = File(moduleRoot, "src/main/java").apply { mkdirs() }
        val androidTestSourceDir = File(moduleRoot, "src/androidTest/java").apply { mkdirs() }
        val libraryFile = File(librarySourceDir, "LibraryFile.kt").apply { writeText("class LibraryFile") }
        val appFile = File(appSourceDir, "AppFile.kt").apply { writeText("class AppFile") }
        val androidTestFile = File(androidTestSourceDir, "AndroidTestFile.kt").apply { writeText("class AndroidTestFile") }

        val task = CompileTask(
            files = listOf(
                CompileFile(CompileFile.Type.Kotlin, androidTestFile, androidTestSourceDir, androidTestModule),
                CompileFile(CompileFile.Type.Kotlin, appFile, appSourceDir, appModule),
                CompileFile(CompileFile.Type.Kotlin, libraryFile, librarySourceDir, libraryModule),
            ),
            outputDir = File(testRoot, "staging"),
            compileStatusHolder = CompileStatusHolder.DEFAULT,
        )

        compiler.compile(task)

        assertEquals(
            listOf(
                "library" to listOf("LibraryFile.kt"),
                "app" to listOf("AppFile.kt"),
                "app.androidTest" to listOf("AndroidTestFile.kt"),
            ),
            compiler.moduleCompileRecords,
        )
    }

    @Test
    fun compile_shouldKeepRootDirFallbackForNonTestModules() {
        val moduleRoot = File(testRoot, "renamed_app")
        val currentModule = createModule("currentApp", moduleRoot, "debug")
        val staleModule = createModule("staleApp", moduleRoot, "debug")
        val context = createContext(currentModule)
        val compiler = RecordingCompiler(context)

        val appSourceDir = File(moduleRoot, "src/main/java").apply { mkdirs() }
        val appFile = File(appSourceDir, "AppFile.kt").apply { writeText("class AppFile") }

        val task = CompileTask(
            files = listOf(CompileFile(CompileFile.Type.Kotlin, appFile, appSourceDir, staleModule)),
            outputDir = File(testRoot, "staging"),
            compileStatusHolder = CompileStatusHolder.DEFAULT,
        )

        compiler.compile(task)

        assertEquals(
            listOf("currentApp" to listOf("AppFile.kt")),
            compiler.moduleCompileRecords,
        )
    }

    @Test
    fun compile_shouldSelectExactSourceSetModuleWhenSharedRootDependencyOrderChanges() {
        val sharedRoot = File(testRoot, "kmpCompose")
        val route = createModule("probeRoute.commonMain", File(testRoot, "probeRoute"), "debug")
        val commonTest = createModule("kmpCompose.commonTest", sharedRoot, "debug")
        val commonMain = createModule(
            name = "kmpCompose.commonMain",
            moduleRootDir = sharedRoot,
            buildVariant = "debug",
            moduleDependencies = listOf(ModuleDependency(route.name)),
        )
        val androidMain = createModule(
            name = "kmpCompose.androidMain",
            moduleRootDir = sharedRoot,
            buildVariant = "debug",
            moduleDependencies = listOf(ModuleDependency(commonMain.name)),
        )
        val compiler = RecordingCompiler(createContext(route, commonTest, commonMain, androidMain))

        val commonDir = File(sharedRoot, "src/commonMain/kotlin").apply { mkdirs() }
        val androidDir = File(sharedRoot, "src/androidMain/kotlin").apply { mkdirs() }
        val commonFile = File(commonDir, "CommonPlatformHelper.kt").apply { writeText("fun f() = 1") }
        val androidFile = File(androidDir, "AndroidHelper.kt").apply { writeText("fun g() = 2") }

        compiler.compile(
            CompileTask(
                files = listOf(
                    CompileFile(CompileFile.Type.Kotlin, androidFile, androidDir, androidMain),
                    CompileFile(CompileFile.Type.Kotlin, commonFile, commonDir, commonMain),
                ),
                outputDir = File(testRoot, "staging"),
                compileStatusHolder = CompileStatusHolder.DEFAULT,
            )
        )

        assertEquals(
            listOf(
                "kmpCompose.commonMain" to listOf("CommonPlatformHelper.kt"),
                "kmpCompose.androidMain" to listOf("AndroidHelper.kt"),
            ),
            compiler.moduleCompileRecords,
        )
    }

    @Test
    fun compile_shouldKeepArbitrarySharedRootSourceSetsSeparateWithoutCommonMain() {
        val sharedRoot = File(testRoot, "multiSource")
        val dep = createModule("dep", File(testRoot, "dep"), "debug")
        val sourceSetA = createModule("multiSource.featureA", sharedRoot, "debug")
        val sourceSetB = createModule(
            name = "multiSource.featureB",
            moduleRootDir = sharedRoot,
            buildVariant = "debug",
            moduleDependencies = listOf(ModuleDependency(dep.name)),
        )
        val compiler = RecordingCompiler(createContext(dep, sourceSetA, sourceSetB))

        val sourceDirB = File(sharedRoot, "src/featureB/kotlin").apply { mkdirs() }
        val fileB = File(sourceDirB, "FeatureB.kt").apply { writeText("class FeatureB") }

        compiler.compile(
            CompileTask(
                files = listOf(CompileFile(CompileFile.Type.Kotlin, fileB, sourceDirB, sourceSetB)),
                outputDir = File(testRoot, "staging"),
                compileStatusHolder = CompileStatusHolder.DEFAULT,
            )
        )

        assertEquals(
            listOf("multiSource.featureB" to listOf("FeatureB.kt")),
            compiler.moduleCompileRecords,
        )
    }

    @Test
    fun compile_shouldFallbackBySourceDirForStaleModuleWithMultipleSharedRootCandidates() {
        val sharedRoot = File(testRoot, "kmpCompose")
        val commonDir = File(sharedRoot, "src/commonMain/kotlin").apply { mkdirs() }
        val androidDir = File(sharedRoot, "src/androidMain/kotlin").apply { mkdirs() }
        val commonFile = File(commonDir, "CommonPlatformHelper.kt").apply { writeText("fun f() = 1") }

        val commonTest = createModule("kmpCompose.commonTest", sharedRoot, "debug")
        val commonMain = createModule("kmpCompose.commonMain", sharedRoot, "debug")
            .copy(sourceDirs = listOf(commonDir))
        val androidMain = createModule("kmpCompose.androidMain", sharedRoot, "debug")
            .copy(sourceDirs = listOf(androidDir))
        val staleModule = createModule("stale.commonMain", sharedRoot, "debug")

        val compiler = RecordingCompiler(createContext(commonTest, androidMain, commonMain))

        compiler.compile(
            CompileTask(
                files = listOf(CompileFile(CompileFile.Type.Kotlin, commonFile, commonDir, staleModule)),
                outputDir = File(testRoot, "staging"),
                compileStatusHolder = CompileStatusHolder.DEFAULT,
            )
        )

        assertEquals(
            listOf("kmpCompose.commonMain" to listOf("CommonPlatformHelper.kt")),
            compiler.moduleCompileRecords,
        )
    }

    @Test
    fun compile_shouldCoalesceKmpSourceSetWithSingleAndroidOwnerWhenBothChangeInSameTask() {
        val sharedRoot = File(testRoot, "kmpCompose")
        val commonDir = File(sharedRoot, "src/commonMain/kotlin").apply { mkdirs() }
        val androidDir = File(sharedRoot, "src/androidMain/kotlin").apply { mkdirs() }
        val commonFile = File(commonDir, "ExpectApi.kt").apply { writeText("expect fun f(): String") }
        val androidFile = File(androidDir, "ActualApi.kt").apply { writeText("actual fun f() = \"ok\"") }

        val commonMain = createModule("kmpCompose.commonMain", sharedRoot, "debug")
            .copy(moduleType = ModuleInfo.Type.Unknown, sourceDirs = listOf(commonDir))
        val androidOwner = createModule("kmpCompose", sharedRoot, "debug")
            .copy(moduleType = ModuleInfo.Type.Library, sourceDirs = listOf(androidDir))
        val compiler = RecordingCompiler(createContext(commonMain, androidOwner))

        // Single source-set compile keeps exact source-set module isolation (#84).
        compiler.compile(
            CompileTask(
                files = listOf(CompileFile(CompileFile.Type.Kotlin, commonFile, commonDir, commonMain)),
                outputDir = File(testRoot, "staging"),
                compileStatusHolder = CompileStatusHolder.DEFAULT,
            )
        )
        assertEquals(
            listOf("kmpCompose.commonMain" to listOf("ExpectApi.kt")),
            compiler.moduleCompileRecords,
        )

        // Editing commonMain + androidOwner together coalesces onto the shared Android owner.
        compiler.moduleCompileRecords.clear()
        compiler.compile(
            CompileTask(
                files = listOf(
                    CompileFile(CompileFile.Type.Kotlin, commonFile, commonDir, commonMain),
                    CompileFile(CompileFile.Type.Kotlin, androidFile, androidDir, androidOwner),
                ),
                outputDir = File(testRoot, "staging"),
                compileStatusHolder = CompileStatusHolder.DEFAULT,
            )
        )
        assertEquals(
            listOf("kmpCompose" to listOf("ExpectApi.kt", "ActualApi.kt")),
            compiler.moduleCompileRecords,
        )
    }

    @Test
    fun splitApkAndCompile_shouldCompileAllBelongsApksForOneModule() {
        val moduleRoot = File(testRoot, "library1")
        val libraryModule = createModule("library1", moduleRoot, "debug")
        val baseUnit = ApkFileUnit("com.example.app", "", true, File("/base.apk"))
        val testUnit = ApkFileUnit("com.example.library1.test", "", true, File("/test.apk"))
        val context = createContext(
            libraryModule,
            apkInfos = listOf(
                ApkInfo(listOf(baseUnit), "com.example.app"),
                ApkInfo(listOf(testUnit), "com.example.library1.test"),
            ),
            moduleBelongsApkMap = ModuleApkBelongs(
                primaryApkMap = mapOf(libraryModule to baseUnit),
                allApkMap = mapOf(libraryModule to listOf(baseUnit, testUnit)),
            ),
        )
        val compiler = RecordingApkCompiler(context)
        val assetDir = File(moduleRoot, "src/main/assets").apply { mkdirs() }
        val assetFile = File(assetDir, "config.json").apply { writeText("{}") }
        val task = CompileTask(
            files = listOf(CompileFile(CompileFile.Type.Asset, assetFile, assetDir, libraryModule)),
            outputDir = File(testRoot, "staging"),
            compileStatusHolder = CompileStatusHolder.DEFAULT,
        )

        compiler.splitApkAndCompile(task)

        assertEquals(
            listOf("/base.apk" to listOf("config.json"), "/test.apk" to listOf("config.json")),
            compiler.apkCompileRecords,
        )
    }

    @Test
    fun compile_shouldShortCircuitBeforeCustomCompilersWhenFirstFails() {
        val moduleRoot = File(testRoot, "app")
        val appModule = createModule("app", moduleRoot, "debug")
        val before1 = ScriptedCustomCompiler(order = 10) { task -> task.allFailed("before1 failed") }
        val before2 = ScriptedCustomCompiler(order = 20) { task ->
            CompileResult(task, task.files.map { Result.success(it) }, emptyList())
        }
        val context = createContextWithCustomCompilers(listOf(before1, before2), appModule)
        val compiler = HookableRecordingCompiler(context, beforeRange = 1..100, afterRange = CompileOrder.noOrder)

        val task = createSingleKotlinTask(moduleRoot, appModule)
        val result = compiler.compile(task)

        assertFalse(result.isAllSuccess)
        assertEquals(1, before1.compileCallCount)
        assertEquals(0, before2.compileCallCount)
        assertTrue(compiler.moduleCompileRecords.isEmpty())
    }

    @Test
    fun compile_shouldShortCircuitBeforeCustomCompilersWhenFirstThrows() {
        val moduleRoot = File(testRoot, "app")
        val appModule = createModule("app", moduleRoot, "debug")
        val before1 = ScriptedCustomCompiler(order = 10) { throw IllegalStateException("before1 boom") }
        val before2 = ScriptedCustomCompiler(order = 20) { task ->
            CompileResult(task, task.files.map { Result.success(it) }, emptyList())
        }
        val context = createContextWithCustomCompilers(listOf(before1, before2), appModule)
        val compiler = HookableRecordingCompiler(context, beforeRange = 1..100, afterRange = CompileOrder.noOrder)

        val task = createSingleKotlinTask(moduleRoot, appModule)
        val result = compiler.compile(task)

        assertFalse(result.isAllSuccess)
        assertEquals(1, before1.compileCallCount)
        assertEquals(0, before2.compileCallCount)
        assertTrue(compiler.moduleCompileRecords.isEmpty())
    }

    @Test
    fun compile_shouldShortCircuitAfterCustomCompilersWhenFirstFails() {
        val moduleRoot = File(testRoot, "app")
        val appModule = createModule("app", moduleRoot, "debug")
        val after1 = ScriptedCustomCompiler(order = 110) { task -> task.allFailed("after1 failed") }
        val after2 = ScriptedCustomCompiler(order = 120) { task ->
            CompileResult(task, task.files.map { Result.success(it) }, emptyList())
        }
        val context = createContextWithCustomCompilers(listOf(after1, after2), appModule)
        val compiler = HookableRecordingCompiler(context, beforeRange = CompileOrder.noOrder, afterRange = 101..200)

        val task = createSingleKotlinTask(moduleRoot, appModule)
        val result = compiler.compile(task)

        assertFalse(result.isAllSuccess)
        assertEquals(1, compiler.moduleCompileRecords.size)
        assertEquals(1, after1.compileCallCount)
        assertEquals(0, after2.compileCallCount)
    }

    @Test
    fun compile_shouldShortCircuitAfterCustomCompilersWhenFirstThrows() {
        val moduleRoot = File(testRoot, "app")
        val appModule = createModule("app", moduleRoot, "debug")
        val after1 = ScriptedCustomCompiler(order = 110) { throw IllegalStateException("after1 boom") }
        val after2 = ScriptedCustomCompiler(order = 120) { task ->
            CompileResult(task, task.files.map { Result.success(it) }, emptyList())
        }
        val context = createContextWithCustomCompilers(listOf(after1, after2), appModule)
        val compiler = HookableRecordingCompiler(context, beforeRange = CompileOrder.noOrder, afterRange = 101..200)

        val task = createSingleKotlinTask(moduleRoot, appModule)
        val result = compiler.compile(task)

        assertFalse(result.isAllSuccess)
        assertEquals(1, compiler.moduleCompileRecords.size)
        assertEquals(1, after1.compileCallCount)
        assertEquals(0, after2.compileCallCount)
    }

    @Test
    fun compile_beforeCustomCompilerConsumesFilesSoBuiltInStageReceivesRemainder() {
        val moduleRoot = File(testRoot, "app")
        val appModule = createModule("app", moduleRoot, "debug")
        val appSourceDir = File(moduleRoot, "src/main/java").apply { mkdirs() }
        val consumedFile = File(appSourceDir, "Consumed.kt").apply { writeText("class Consumed") }
        val remainingFile = File(appSourceDir, "Remaining.kt").apply { writeText("class Remaining") }

        val consumerCompiler = object : ICompiler {
            override val order: Int = 10
            override val supportedTypes: List<CompileFile.Type> = CompileFile.Type.values().toList()
            override fun consumeFiles(files: List<CompileFile>): List<CompileFile> =
                files.filter { it.file != consumedFile }
            override fun compile(task: CompileTask): CompileResult = CompileResult.empty(task)
            override fun dispose() = Unit
        }
        val context = createContextWithCustomCompilers(listOf(consumerCompiler), appModule)
        val compiler = HookableRecordingCompiler(context, beforeRange = 1..20, afterRange = 100..120)
        val task = CompileTask(
            files = listOf(
                CompileFile(CompileFile.Type.Kotlin, consumedFile, appSourceDir, appModule),
                CompileFile(CompileFile.Type.Kotlin, remainingFile, appSourceDir, appModule),
            ),
            outputDir = File(testRoot, "staging"),
            compileStatusHolder = CompileStatusHolder.DEFAULT,
        )

        val result = compiler.compile(task)

        assertTrue(result.isAllSuccess)
        assertEquals(listOf("app" to listOf("Remaining.kt")), compiler.moduleCompileRecords)
    }

    @Test
    fun compile_stopsSubsequentModulesAndMarksRemainingFilesFailedWhenFirstModuleFails() {
        val libRoot = File(testRoot, "library")
        val appRoot = File(testRoot, "app")
        val libModule = createModule("library", libRoot, "debug")
        val appModule = createModule("app", appRoot, "debug", moduleDependencies = listOf(ModuleDependency("library")))
        val context = createContext(libModule, appModule)

        val libSrc = File(libRoot, "src/main/java").apply { mkdirs() }
        val appSrc = File(appRoot, "src/main/java").apply { mkdirs() }
        val libFile = File(libSrc, "LibFail.kt").apply { writeText("class LibFail") }
        val appFile = File(appSrc, "AppSkip.kt").apply { writeText("class AppSkip") }

        val compiler = object : BaseCompiler(context, TestGlobal.mockParentDisposable) {
            val compiledModules = mutableListOf<String>()
            override val supportedTypes: List<CompileFile.Type> = listOf(CompileFile.Type.Kotlin)
            override fun doModuleCompile(task: CompileTask, module: ModuleInfo): CompileResult {
                compiledModules.add(module.name)
                return CompileResult(
                    task,
                    task.files.map { Result.failure(CompileError(it, listOf(1L to "compile failed"))) },
                    emptyList(),
                )
            }
        }
        val task = CompileTask(
            files = listOf(
                CompileFile(CompileFile.Type.Kotlin, appFile, appSrc, appModule),
                CompileFile(CompileFile.Type.Kotlin, libFile, libSrc, libModule),
            ),
            outputDir = File(testRoot, "staging"),
            compileStatusHolder = CompileStatusHolder.DEFAULT,
        )

        val result = compiler.compile(task)

        assertFalse(result.isAllSuccess)
        assertEquals(listOf("library"), compiler.compiledModules)
        assertEquals(2, result.failedFiles.size)
    }

    @Test
    fun compile_stopsBeforeSecondModuleWhenCanceledDuringFirstModule() {
        val libRoot = File(testRoot, "library")
        val appRoot = File(testRoot, "app")
        val libModule = createModule("library", libRoot, "debug")
        val appModule = createModule("app", appRoot, "debug", moduleDependencies = listOf(ModuleDependency("library")))
        val context = createContext(libModule, appModule)

        val libSrc = File(libRoot, "src/main/java").apply { mkdirs() }
        val appSrc = File(appRoot, "src/main/java").apply { mkdirs() }
        val libFile = File(libSrc, "Lib.kt").apply { writeText("class Lib") }
        val appFile = File(appSrc, "App.kt").apply { writeText("class App") }

        val statusHolder = object : CompileStatusHolder {
            override var isShouldCancel: Boolean = false
            override fun setCompileFiles(files: List<CompileFile>) = Unit
            override fun onFilesCompiled(files: List<CompileFile>) = Unit
            override fun cancel() { isShouldCancel = true }
        }
        val compiler = object : BaseCompiler(context, TestGlobal.mockParentDisposable) {
            val compiledModules = mutableListOf<String>()
            override val supportedTypes: List<CompileFile.Type> = listOf(CompileFile.Type.Kotlin)
            override fun doModuleCompile(task: CompileTask, module: ModuleInfo): CompileResult {
                compiledModules.add(module.name)
                statusHolder.cancel()
                return CompileResult(task, task.files.map { Result.success(it) }, emptyList())
            }
        }
        val task = CompileTask(
            files = listOf(
                CompileFile(CompileFile.Type.Kotlin, libFile, libSrc, libModule),
                CompileFile(CompileFile.Type.Kotlin, appFile, appSrc, appModule),
            ),
            outputDir = File(testRoot, "staging"),
            compileStatusHolder = statusHolder,
        )

        val result = compiler.compile(task)

        assertFalse(result.isAllSuccess)
        assertEquals(listOf("library"), compiler.compiledModules)
    }

    @Test
    fun compile_throwsOnUnsupportedFileTypeAndUnmappedModule() {
        val moduleRoot = File(testRoot, "app")
        val appModule = createModule("app", moduleRoot, "debug")
        val unknownModule = createModule("unknown", File(testRoot, "unknown"), "debug")
        val context = createContext(appModule)
        val compiler = RecordingCompiler(context)

        val srcDir = File(moduleRoot, "src/main/java").apply { mkdirs() }
        val javaFile = File(srcDir, "Sample.java").apply { writeText("class Sample {}") }
        val unsupportedTask = CompileTask(
            files = listOf(CompileFile(CompileFile.Type.Java, javaFile, srcDir, appModule)),
            outputDir = File(testRoot, "staging_unsupported"),
            compileStatusHolder = CompileStatusHolder.DEFAULT,
        )
        kotlin.test.assertFailsWith<com.sickworm.intellij.jugg.JuggInternalException> {
            compiler.compile(unsupportedTask)
        }

        val unknownSrc = File(testRoot, "unknown/src/main/java").apply { mkdirs() }
        val unknownFile = File(unknownSrc, "Orphan.kt").apply { writeText("class Orphan") }
        val unmappedTask = CompileTask(
            files = listOf(CompileFile(CompileFile.Type.Kotlin, unknownFile, unknownSrc, unknownModule)),
            outputDir = File(testRoot, "staging_unmapped"),
            compileStatusHolder = CompileStatusHolder.DEFAULT,
        )
        kotlin.test.assertFailsWith<com.sickworm.intellij.jugg.JuggInternalException> {
            compiler.compile(unmappedTask)
        }
    }

    private fun createSingleKotlinTask(moduleRoot: File, appModule: ModuleInfo): CompileTask {
        val appSourceDir = File(moduleRoot, "src/main/java").apply { mkdirs() }
        val appFile = File(appSourceDir, "AppFile.kt").apply { writeText("class AppFile") }
        return CompileTask(
            files = listOf(CompileFile(CompileFile.Type.Kotlin, appFile, appSourceDir, appModule)),
            outputDir = File(testRoot, "staging"),
            compileStatusHolder = CompileStatusHolder.DEFAULT,
        )
    }

    private fun createContextWithCustomCompilers(
        customCompilers: List<ICompiler>,
        vararg modules: ModuleInfo,
    ): ICompileContext {
        val baseContext = createContext(*modules)
        return object : ICompileContext by baseContext {
            override val customCompilers: List<ICompiler> = customCompilers
        }
    }

    private fun createContext(
        vararg modules: ModuleInfo,
        apkInfos: List<ApkInfo>? = null,
        moduleBelongsApkMap: ModuleApkBelongs? = null,
    ): SimpleCompileContext {
        val moduleMap = linkedMapOf<String, ModuleInfo>()
        modules.forEach { moduleMap[it.name] = it }
        return SimpleCompileContext(
            logger = TestGlobal.logger,
            tempCompileDir = File(testRoot, "compiled"),
            tempModuleDir = File(testRoot, "temp_module"),
            androidHome = TestGlobal.androidHome,
            androidJar = TestGlobal.androidJar,
            modules = moduleMap,
            apkInfos = apkInfos ?: listOf(ApkInfo(File(testRoot, "app.apk"), "com.example.myapplication")),
            projectDir = testRoot,
            incrementalDataDir = File(testRoot, "incremental"),
            deployedFiles = mutableListOf(),
            customModuleBelongsApkMap = moduleBelongsApkMap,
        )
    }

    private fun createModule(
        name: String,
        moduleRootDir: File,
        buildVariant: String,
        moduleDependencies: List<ModuleDependency> = emptyList(),
        instrumentationTargetPackage: String? = null,
    ): ModuleInfo {
        return ModuleInfo.virtualModule.copy(
            name = name,
            moduleType = ModuleInfo.Type.Library,
            projectRootDir = testRoot,
            moduleRootDir = moduleRootDir,
            buildVariant = buildVariant,
            buildPathInfo = ModuleBuildPathInfo(testRoot, moduleRootDir, buildVariant, buildDirRelativePath = ""),
            moduleDependencies = moduleDependencies,
            instrumentationTargetPackage = instrumentationTargetPackage,
        )
    }

    private class RecordingCompiler(context: ICompileContext) : BaseCompiler(context, TestGlobal.mockParentDisposable) {
        val moduleCompileRecords = mutableListOf<Pair<String, List<String>>>()

        override val supportedTypes: List<CompileFile.Type> = listOf(CompileFile.Type.Kotlin)

        override fun doModuleCompile(task: CompileTask, module: ModuleInfo): CompileResult {
            moduleCompileRecords.add(module.name to task.files.map { it.file.name })
            return CompileResult(task, task.files.map { Result.success(it) }, emptyList())
        }
    }

    private class RecordingApkCompiler(context: ICompileContext) : BaseCompiler(context, TestGlobal.mockParentDisposable) {
        val apkCompileRecords = mutableListOf<Pair<String, List<String>>>()

        override val supportedTypes: List<CompileFile.Type> = listOf(CompileFile.Type.Asset)

        override fun doModuleCompile(task: CompileTask, module: ModuleInfo): CompileResult {
            return CompileResult(task, emptyList(), emptyList())
        }

        override fun doApkCompile(task: CompileTask, apkFileUnit: ApkFileUnit): CompileResult {
            apkCompileRecords.add(apkFileUnit.apkFile.path to task.files.map { it.file.name })
            return CompileResult(task, task.files.map { Result.success(it) }, emptyList())
        }
    }

    private class HookableRecordingCompiler(
        context: ICompileContext,
        beforeRange: IntRange,
        afterRange: IntRange,
    ) : BaseCompiler(context, TestGlobal.mockParentDisposable) {
        val moduleCompileRecords = mutableListOf<Pair<String, List<String>>>()

        override val supportedTypes: List<CompileFile.Type> = listOf(CompileFile.Type.Kotlin)
        override val beforeCompileOrderRange: IntRange = beforeRange
        override val afterCompileOrderRange: IntRange = afterRange

        override fun doModuleCompile(task: CompileTask, module: ModuleInfo): CompileResult {
            moduleCompileRecords.add(module.name to task.files.map { it.file.name })
            val outClassFile = File(task.outputDir, "AppFile.class").apply {
                parentFile.mkdirs()
                writeBytes(byteArrayOf(0xCA.toByte(), 0xFE.toByte(), 0xBA.toByte(), 0xBE.toByte()))
            }
            return CompileResult(
                task,
                task.files.map { Result.success(it) },
                listOf(CompileOutput(CompileOutput.Type.Class, outClassFile, task.outputDir)),
            )
        }
    }

    private class ScriptedCustomCompiler(
        override val order: Int,
        private val action: (CompileTask) -> CompileResult,
    ) : ICompiler {
        var compileCallCount: Int = 0
            private set

        override val supportedTypes: List<CompileFile.Type> = CompileFile.Type.values().toList()

        override fun compile(task: CompileTask): CompileResult {
            compileCallCount++
            return action(task)
        }

        override fun dispose() = Unit
    }
}
