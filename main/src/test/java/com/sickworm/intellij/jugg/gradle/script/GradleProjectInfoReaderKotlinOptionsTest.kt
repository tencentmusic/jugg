package com.sickworm.intellij.jugg.gradle.script

import com.sickworm.intellij.jugg.project.info.ModuleInfo
import org.gradle.api.Project
import org.gradle.api.Task
import org.gradle.api.artifacts.Configuration
import org.gradle.api.artifacts.ConfigurationContainer
import org.gradle.api.artifacts.DependencySet
import org.gradle.api.execution.TaskExecutionGraph
import org.gradle.api.file.Directory
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.file.ProjectLayout
import org.gradle.api.invocation.Gradle
import org.gradle.api.plugins.ExtensionContainer
import org.gradle.api.plugins.PluginContainer
import org.gradle.api.provider.Provider
import org.gradle.api.tasks.TaskContainer
import org.gradle.StartParameter
import org.gradle.TaskExecutionRequest
import org.junit.Assert.assertEquals
import org.junit.Test
import org.mockito.Mockito
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import java.io.File

class GradleProjectInfoReaderKotlinOptionsTest {

    @Test
    fun `failing kotlin pluginClasspath still retains Android module metadata`() {
        val mainJava = File("/project/app/src/main/java")
        val sourceSets = SourceSets(
            mapOf("main" to AndroidSourceSetStub("main", javaDirs = listOf(mainJava))),
        )
        val brokenPluginClasspath = mock<org.gradle.api.file.FileCollection>()
        whenever(brokenPluginClasspath.iterator()).thenThrow(
            IllegalStateException("Resolution of the configuration ':app:kotlinCompilerPluginClasspath' was attempted without an exclusive lock."),
        )
        val module = createReader(
            kotlinTask = kotlinTask(pluginClasspath = brokenPluginClasspath),
            kotlinTaskName = "compileDebugKotlin",
            hasLegacyKotlinPlugin = true,
            androidExt = AndroidExtension(sourceSets = sourceSets),
        ).getProjectInfo(false).modules.getValue("app")

        assertEquals("36", module.compileVersion)
        assertEquals("com.example.app", module.namespace)
        assertEquals(listOf(mainJava), module.sourceDirs)
        assertEquals(null, module.kotlinPlugins)
    }

    @Test
    fun `KMP JVM target is a Java library and retains its configured build directory`() {
        val module = createReader(kotlinTask(), "compileKotlinJvm", true,
            isAndroidApplication = false,
            kotlinExtension = MultiplatformExtension(listOf(KotlinTarget("common"), KotlinTarget("jvm"))),
            buildDir = File("/project/build/app"),
        ).getProjectInfo(false).modules.getValue("app")
        assertEquals(ModuleInfo.Type.JavaLibrary, module.moduleType)
        assertEquals(File("/project/build/app"), module.buildPathInfo.buildDir)
    }

    @Test
    fun `KMP without a JVM target remains unknown`() {
        for (targets in listOf(emptyList(), listOf(KotlinTarget("common"), KotlinTarget("js"), KotlinTarget("native")))) {
            val module = createReader(kotlinTask(), "unused", true, isAndroidApplication = false,
                kotlinExtension = MultiplatformExtension(targets),
            ).getProjectInfo(false).modules.getValue("app")
            assertEquals(ModuleInfo.Type.Unknown, module.moduleType)
        }
    }

    @Test
    fun `Android module retains its type when KMP also exposes a JVM target`() {
        val module = createReader(kotlinTask(), "compileDebugKotlin", true,
            kotlinExtension = MultiplatformExtension(listOf(KotlinTarget("jvm"))),
        ).getProjectInfo(false).modules.getValue("app")
        assertEquals(ModuleInfo.Type.Application, module.moduleType)
    }

    @Test
    fun `flavored variant collects main, buildType, flavor, and variant source sets`() {
        val mainRes = File("/project/app/src/main/res")
        val debugRes = File("/project/app/src/debug/res")
        val proRes = File("/project/app/src/pro/res")
        val proDebugRes = File("/project/app/src/proDebug/res")
        val proJava = File("/project/app/src/pro/java")
        val sourceSets = SourceSets(
            mapOf(
                "main" to AndroidSourceSetStub("main", resDirs = listOf(mainRes)),
                "debug" to AndroidSourceSetStub("debug", resDirs = listOf(debugRes)),
                "pro" to AndroidSourceSetStub("pro", javaDirs = listOf(proJava), resDirs = listOf(proRes)),
                "proDebug" to AndroidSourceSetStub("proDebug", resDirs = listOf(proDebugRes)),
            ),
        )
        val variant = AndroidVariant(
            name = "proDebug",
            sourceSets = listOf(
                NamedItem("main"),
                NamedItem("debug"),
                NamedItem("pro"),
                NamedItem("proDebug"),
            ),
        )
        val module = createReader(
            kotlinTask = kotlinTask(),
            kotlinTaskName = "compileProDebugKotlin",
            hasLegacyKotlinPlugin = true,
            androidExt = AndroidExtension(
                sourceSets = sourceSets,
                variants = listOf(variant),
            ),
            runtimeClasspathName = "proDebugRuntimeClasspath",
        ).getProjectInfo(false).modules.getValue("app")

        assertEquals("proDebug", module.buildVariant)
        assertEquals(listOf(mainRes, debugRes, proRes, proDebugRes), module.resourceDirs)
        assertEquals(listOf(proJava), module.sourceDirs)
    }

    @Test
    fun `flavored variant resolves buildType and flavor source sets without variant sourceSets`() {
        val mainRes = File("/project/app/src/main/res")
        val debugRes = File("/project/app/src/debug/res")
        val proRes = File("/project/app/src/pro/res")
        val sourceSets = SourceSets(
            mapOf(
                "main" to AndroidSourceSetStub("main", resDirs = listOf(mainRes)),
                "debug" to AndroidSourceSetStub("debug", resDirs = listOf(debugRes)),
                "pro" to AndroidSourceSetStub("pro", resDirs = listOf(proRes)),
            ),
        )
        val variant = AndroidVariant(name = "proDebug", sourceSets = null)
        val module = createReader(
            kotlinTask = kotlinTask(),
            kotlinTaskName = "compileProDebugKotlin",
            hasLegacyKotlinPlugin = true,
            androidExt = AndroidExtension(
                sourceSets = sourceSets,
                variants = listOf(variant),
                buildTypes = listOf(NamedItem("debug"), NamedItem("release")),
                productFlavors = listOf(NamedItem("free"), NamedItem("pro")),
            ),
            runtimeClasspathName = "proDebugRuntimeClasspath",
        ).getProjectInfo(false).modules.getValue("app")

        assertEquals("proDebug", module.buildVariant)
        assertEquals(listOf(mainRes, debugRes, proRes), module.resourceDirs)
    }

    class MultiplatformExtension(val targets: List<KotlinTarget>)
    class KotlinTarget(val platformType: String)

    @Test
    fun `built-in Kotlin compiler options populate project info without legacy plugin`() {
        val jvmTarget = mock<Provider<JvmTargetValue>>()
        whenever(jvmTarget.orNull).thenReturn(JvmTargetValue("11"))
        val freeCompilerArgs = mock<Provider<List<String>>>()
        whenever(freeCompilerArgs.orNull).thenReturn(listOf("-Xexpect-actual-classes"))
        val compilerOptions = CompilerOptions(jvmTarget, freeCompilerArgs)
        val kotlinTask = kotlinTask(compilerOptions)

        val module = createReader(
            kotlinTask = kotlinTask,
            kotlinTaskName = "compileDebugKotlin",
            hasLegacyKotlinPlugin = false,
        )
            .getProjectInfo(false).modules.getValue("app")

        assertEquals("11", module.kotlinJvmTarget)
        assertEquals(listOf("-Xexpect-actual-classes"), module.kotlinFreeCompilerArgs)
    }

    @Test
    fun `AGP 9 KMP Android compiler options populate project info`() {
        val jvmTarget = mock<Provider<JvmTargetValue>>()
        whenever(jvmTarget.orNull).thenReturn(JvmTargetValue("17"))
        val freeCompilerArgs = mock<Provider<List<String>>>()
        whenever(freeCompilerArgs.orNull).thenReturn(emptyList())

        val module = createReader(
            kotlinTask = kotlinTask(CompilerOptions(jvmTarget, freeCompilerArgs)),
            kotlinTaskName = "compileAndroidMain",
            hasLegacyKotlinPlugin = true,
            isAndroidApplication = false,
            isAndroidKmp = true,
        ).getProjectInfo(false).modules.getValue("app")

        assertEquals("17", module.kotlinJvmTarget)
    }

    @Test
    fun `typed compiler options optIn becomes opt-in free compiler arg for KMP`() {
        val jvmTarget = mock<Provider<JvmTargetValue>>()
        whenever(jvmTarget.orNull).thenReturn(JvmTargetValue("17"))
        val freeCompilerArgs = mock<Provider<List<String>>>()
        whenever(freeCompilerArgs.orNull).thenReturn(emptyList())
        val optIn = mock<Provider<List<String>>>()
        whenever(optIn.orNull).thenReturn(listOf("kotlin.experimental.ExperimentalObjCRefinement"))

        val module = createReader(
            kotlinTask = kotlinTask(CompilerOptions(jvmTarget, freeCompilerArgs, optIn)),
            kotlinTaskName = "compileAndroidMain",
            hasLegacyKotlinPlugin = true,
            isAndroidApplication = false,
            isAndroidKmp = true,
        ).getProjectInfo(false).modules.getValue("app")

        assertEquals(
            listOf("-opt-in=kotlin.experimental.ExperimentalObjCRefinement"),
            module.kotlinFreeCompilerArgs,
        )
    }

    @Test
    fun `typed compiler options optIn does not duplicate an existing free compiler arg`() {
        val jvmTarget = mock<Provider<JvmTargetValue>>()
        whenever(jvmTarget.orNull).thenReturn(JvmTargetValue("11"))
        val freeCompilerArgs = mock<Provider<List<String>>>()
        whenever(freeCompilerArgs.orNull).thenReturn(
            listOf(
                "-Xexpect-actual-classes",
                "-opt-in=kotlin.experimental.ExperimentalObjCRefinement",
            )
        )
        val optIn = mock<Provider<List<String>>>()
        whenever(optIn.orNull).thenReturn(
            listOf("kotlin.experimental.ExperimentalObjCRefinement", "kotlin.RequiresOptIn")
        )

        val module = createReader(
            kotlinTask = kotlinTask(CompilerOptions(jvmTarget, freeCompilerArgs, optIn)),
            kotlinTaskName = "compileAndroidMain",
            hasLegacyKotlinPlugin = true,
            isAndroidApplication = false,
            isAndroidKmp = true,
        ).getProjectInfo(false).modules.getValue("app")

        assertEquals(
            listOf(
                "-Xexpect-actual-classes",
                "-opt-in=kotlin.experimental.ExperimentalObjCRefinement",
                "-opt-in=kotlin.RequiresOptIn",
            ),
            module.kotlinFreeCompilerArgs,
        )
    }

    @Test
    fun `legacy Kotlin options remain supported`() {
        val kotlinTask = kotlinTask(legacyOptions = LegacyKotlinOptions("1.8", listOf("-Xlegacy")))

        val module = createReader(
            kotlinTask = kotlinTask,
            kotlinTaskName = "compileDebugKotlinAndroid",
            hasLegacyKotlinPlugin = true,
        )
            .getProjectInfo(false).modules.getValue("app")

        assertEquals("1.8", module.kotlinJvmTarget)
        assertEquals(listOf("-Xlegacy"), module.kotlinFreeCompilerArgs)
    }

    @Test
    fun `compiler plugin options populate project info`() {
        val pluginOptions = listOf(
            "plugin:dev.zacsweers.moshix.compiler:enabled=true",
            "plugin:dev.zacsweers.moshix.compiler:enableSealed=true",
        )

        val module = createReader(
            kotlinTask = kotlinTask(pluginOptions = pluginOptions),
            kotlinTaskName = "compileDebugKotlin",
            hasLegacyKotlinPlugin = true,
        )
            .getProjectInfo(false).modules.getValue("app")

        assertEquals(pluginOptions, module.kotlinPluginOptions)
    }

    @Test
    fun ksp1ReadsSelectedKmpTaskArtifactsAndOptions() {
        val task = Mockito.mock(Task::class.java, Mockito.withSettings().extraInterfaces(Ksp1TaskModel::class.java))
        whenever(task.name).thenReturn("kspDebugKotlinAndroid")
        val options = mock<Provider<List<KspOption>>>()
        whenever(options.orNull).thenReturn(listOf(KspOption("apclasspath", "/project/infra/build/custom.jar"),
            KspOption("apoption", "MODULE_NAME=debug"), KspOption("apoption", "token=a=b")))
        whenever((task as Ksp1TaskModel).options).thenReturn(options)
        val runtime = mock<org.gradle.api.file.FileCollection>()
        whenever(runtime.files).thenReturn(setOf(File("/cache/symbol-processing-2.1.20-1.0.32.jar")))
        whenever(task.pluginClasspath).thenReturn(runtime)
        val module = createReader(kotlinTask = kotlinTask(), kotlinTaskName = "compileDebugKotlinAndroid",
            hasLegacyKotlinPlugin = true, kspTask = task).getProjectInfo(false).modules.getValue("app")
        assertEquals(listOf(File("/project/infra/build/custom.jar")), module.kspInfo!!.processorDependencies.map { it.file })
        assertEquals(mapOf("MODULE_NAME" to "debug", "token" to "a=b"), module.kspInfo?.arguments)
        assertEquals(false, module.kspInfo?.useKsp2)
        assertEquals(runtime.files.toList(), module.kspInfo!!.runtimeDependencies.map { it.file })
    }

    @Test
    fun ksp2ReadsAnalysisEngineAndEffectiveProcessorArguments() {
        val task = Mockito.mock(Task::class.java, Mockito.withSettings().extraInterfaces(Ksp2TaskModel::class.java))
        whenever(task.name).thenReturn("kspDebugKotlinAndroid")
        val processors = mock<org.gradle.api.file.FileCollection>()
        whenever(processors.files).thenReturn(setOf(File("/project/infra/build/custom.jar")))
        val runtime = mock<org.gradle.api.file.FileCollection>()
        whenever(runtime.files).thenReturn(setOf(File("/cache/symbol-processing-aa-embeddable-2.1.20-1.0.32.jar")))
        val args = mock<Provider<Map<String, String>>>()
        whenever(args.orNull).thenReturn(mapOf("AROUTER_MODULE_NAME" to "debug"))
        whenever((task as Ksp2TaskModel).kspConfig).thenReturn(KspConfig(processors, args))
        whenever(task.kspClasspath).thenReturn(runtime)
        val module = createReader(kotlinTask = kotlinTask(), kotlinTaskName = "compileDebugKotlinAndroid",
            hasLegacyKotlinPlugin = true, kspTask = task).getProjectInfo(false).modules.getValue("app")
        assertEquals(processors.files.toList(), module.kspInfo!!.processorDependencies.map { it.file })
        assertEquals(runtime.files.toList(), module.kspInfo!!.runtimeDependencies.map { it.file })
        assertEquals(true, module.kspInfo?.useKsp2)
        assertEquals(mapOf("AROUTER_MODULE_NAME" to "debug"), module.kspInfo?.arguments)
        assertEquals("2.1", module.kspInfo?.languageVersion)
    }

    interface Ksp1TaskModel {
        val options: Provider<List<KspOption>>
        val pluginClasspath: org.gradle.api.file.FileCollection
    }
    interface Ksp2TaskModel {
        val kspConfig: KspConfig
        val kspClasspath: org.gradle.api.file.FileCollection
    }
    class KspOption(val key: String, val value: String)
    class KspConfig(val processorClasspath: org.gradle.api.file.FileCollection,
        val processorOptions: Provider<Map<String, String>>) {
        fun getLanguageVersion(): String = "2.1"
        fun getApiVersion(): String = "2.1"
    }

    private fun createReader(
        kotlinTask: Task,
        kotlinTaskName: String,
        hasLegacyKotlinPlugin: Boolean,
        isAndroidApplication: Boolean = true,
        isAndroidKmp: Boolean = false,
        kspTask: Task? = null,
        kotlinExtension: MultiplatformExtension? = null,
        buildDir: File = File("/project/app/build"),
        androidExt: AndroidExtension = AndroidExtension(),
        runtimeClasspathName: String = "debugRuntimeClasspath",
    ): GradleProjectInfoReader {
        val projectDir = File("/project")
        val appDir = File(projectDir, "app")
        val gradle = gradle()
        val appProject = mock<Project>()
        val plugins = mock<PluginContainer>()
        whenever(plugins.hasPlugin(any<String>())).thenAnswer {
            when (it.getArgument<String>(0)) {
                "com.android.application" -> isAndroidApplication
                "com.android.kotlin.multiplatform.library" -> isAndroidKmp
                "org.jetbrains.kotlin.multiplatform" -> hasLegacyKotlinPlugin
                else -> false
            }
        }
        val tasks = mock<TaskContainer>()
        whenever(tasks.findByName(kotlinTaskName)).thenReturn(kotlinTask)
        whenever(tasks.findByName("kspDebugKotlinAndroid")).thenReturn(kspTask)
        whenever(tasks.iterator()).thenReturn(mutableListOf<Task>().iterator())
        val configurations = mock<ConfigurationContainer>()
        // Application modules must expose a variant runtime classpath, like real Gradle.
        whenever(configurations.names).thenReturn(sortedSetOf(runtimeClasspathName))
        val runtimeDependencies = mock<DependencySet>()
        whenever(runtimeDependencies.isEmpty()).thenReturn(true)
        val runtimeClasspath = mock<Configuration>()
        whenever(runtimeClasspath.allDependencies).thenReturn(runtimeDependencies)
        whenever(configurations.findByName(runtimeClasspathName)).thenReturn(runtimeClasspath)
        val extensions = mock<ExtensionContainer>()
        whenever(extensions.getByName("android")).thenReturn(androidExt)
        whenever(extensions.findByName("kapt")).thenReturn(null)
        whenever(extensions.findByName("kotlin")).thenReturn(kotlinExtension)
        val appLayout = layout(buildDir)

        whenever(appProject.path).thenReturn(":app")
        whenever(appProject.name).thenReturn("app")
        whenever(appProject.projectDir).thenReturn(appDir)
        whenever(appProject.plugins).thenReturn(plugins)
        whenever(appProject.tasks).thenReturn(tasks)
        whenever(appProject.configurations).thenReturn(configurations)
        whenever(appProject.extensions).thenReturn(extensions)
        whenever(appProject.layout).thenReturn(appLayout)
        whenever(appProject.gradle).thenReturn(gradle)

        val rootProject = mock<Project>()
        whenever(rootProject.gradle).thenReturn(gradle)
        whenever(rootProject.projectDir).thenReturn(projectDir)
        whenever(rootProject.subprojects).thenReturn(setOf(appProject))
        return GradleProjectInfoReader(rootProject, null, projectDir)
    }

    private fun gradle(): Gradle {
        val taskGraph = mock<TaskExecutionGraph>()
        whenever(taskGraph.allTasks).thenReturn(emptyList())
        val startParameter = mock<StartParameter>()
        whenever(startParameter.taskRequests).thenReturn(emptyList<TaskExecutionRequest>())
        val gradle = mock<Gradle>()
        whenever(gradle.taskGraph).thenReturn(taskGraph)
        whenever(gradle.startParameter).thenReturn(startParameter)
        return gradle
    }

    private fun layout(buildDir: File): ProjectLayout {
        val directory = mock<Directory>()
        whenever(directory.asFile).thenReturn(buildDir)
        val buildDirectory = mock<DirectoryProperty>()
        whenever(buildDirectory.get()).thenReturn(directory)
        val layout = mock<ProjectLayout>()
        whenever(layout.buildDirectory).thenReturn(buildDirectory)
        return layout
    }

    private fun kotlinTask(
        compilerOptions: CompilerOptions? = null,
        legacyOptions: LegacyKotlinOptions? = null,
        pluginOptions: List<String> = emptyList(),
        pluginClasspath: org.gradle.api.file.FileCollection? = null,
    ): Task {
        val task = Mockito.mock(
            Task::class.java,
            Mockito.withSettings().extraInterfaces(KotlinTaskModel::class.java),
        )
        val model = task as KotlinTaskModel
        whenever(model.compilerOptions).thenReturn(compilerOptions)
        whenever(model.kotlinOptions).thenReturn(legacyOptions)
        whenever(model.pluginClasspath).thenReturn(pluginClasspath)
        val pluginData = mock<Provider<KotlinPluginData>>()
        whenever(pluginData.orNull).thenReturn(KotlinPluginData(KotlinPluginOptions(pluginOptions)))
        whenever(model.`getKotlinPluginData$kotlin_gradle_plugin_common`()).thenReturn(pluginData)
        return task
    }

    interface KotlinTaskModel {
        val compilerOptions: CompilerOptions?
        val kotlinOptions: LegacyKotlinOptions?
        val pluginClasspath: org.gradle.api.file.FileCollection?
        fun `getKotlinPluginData$kotlin_gradle_plugin_common`(): Provider<KotlinPluginData>?
    }

    class KotlinPluginData(private val options: KotlinPluginOptions) {
        fun getOptions(): KotlinPluginOptions = options
    }

    class KotlinPluginOptions(private val arguments: List<String>) {
        fun getArguments(): List<String> = arguments
    }

    class CompilerOptions(
        private val jvmTarget: Provider<JvmTargetValue>,
        private val freeCompilerArgs: Provider<List<String>>,
        private val optIn: Provider<List<String>>? = null,
    ) {
        fun getJvmTarget(): Provider<JvmTargetValue> = jvmTarget

        fun getFreeCompilerArgs(): Provider<List<String>> = freeCompilerArgs

        fun getOptIn(): Provider<List<String>>? = optIn
    }

    class JvmTargetValue(private val target: String) {
        fun getTarget(): String = target
    }

    class LegacyKotlinOptions(
        private val jvmTarget: String,
        private val freeCompilerArgs: List<String>,
    ) {
        fun getJvmTarget(): String = jvmTarget

        fun getFreeCompilerArgs(): List<String> = freeCompilerArgs
    }

    private class AndroidExtension(
        private val sourceSets: SourceSets = SourceSets(),
        private val variants: List<Any> = listOf(AndroidVariant()),
        private val buildTypes: List<NamedItem> = emptyList(),
        private val productFlavors: List<NamedItem> = emptyList(),
    ) {
        fun getCompileSdkVersion(): String = "android-36"

        fun getBuildToolsVersion(): String = "35.0.0"

        fun getCompileOptions(): CompileOptions = CompileOptions()

        fun getDefaultConfig(): DefaultConfig = DefaultConfig()

        fun getExtensions(): LegacyExtensions = LegacyExtensions()

        fun getSourceSets(): SourceSets = sourceSets

        fun getApplicationVariants(): List<Any> = variants

        fun getBuildTypes(): List<NamedItem> = buildTypes

        fun getProductFlavors(): List<NamedItem> = productFlavors

        fun getSigningConfigs(): List<Any> = emptyList()

        fun getNamespace(): String = "com.example.app"
    }

    private class CompileOptions {
        fun getSourceCompatibility(): String = "11"

        fun getTargetCompatibility(): String = "11"
    }

    private class AndroidVariant(
        private val name: String = "debug",
        private val sourceSets: List<NamedItem>? = null,
    ) {
        fun getName(): String = name

        fun getSigningConfig(): Any? = null

        fun getSourceSets(): List<NamedItem>? = sourceSets
    }

    private class NamedItem(private val name: String) {
        fun getName(): String = name
    }

    private class AndroidSourceSetStub(
        private val name: String,
        private val javaDirs: List<File> = emptyList(),
        private val resDirs: List<File> = emptyList(),
    ) {
        fun getName(): String = name

        fun getJavaDirectories(): Collection<File> = javaDirs

        fun getKotlinDirectories(): Collection<File> = emptyList()

        fun getResDirectories(): Collection<File> = resDirs

        fun getAssetsDirectories(): Collection<File> = emptyList()

        fun getManifestFile(): File = File("/project/app/src/$name/AndroidManifest.xml")
    }

    private class DefaultConfig {
        fun getMinSdkVersion(): MinSdkVersion = MinSdkVersion()

        fun getManifestPlaceholders(): Map<String, String> = emptyMap()

        fun getApplicationId(): String = "com.example.app"
    }

    private class MinSdkVersion {
        fun getApiLevel(): Int = 24
    }

    @Suppress("UNUSED_PARAMETER")
    private class LegacyExtensions {
        fun getByName(name: String): Any? = null
    }

    private class SourceSets(
        private val entries: Map<String, AndroidSourceSetStub> = emptyMap(),
    ) {
        fun findByName(name: String): Any? = entries[name]
    }
}
