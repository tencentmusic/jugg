@file:Suppress("DEPRECATION", "unused")

package com.sickworm.intellij.jugg.gradle.script

import com.sickworm.intellij.jugg.project.runtime.JuggPathManager
import org.gradle.api.Project
import org.gradle.api.Task
import org.gradle.api.provider.Property
import java.io.File

/**
 * GradleApplicationInjector wires manifest/runtime dependency hooks into Android application variants.
 */
class GradleApplicationInjector(
    private val rootProject: Project,
) {

    companion object {
        const val PARAM_ENABLE = "jugg.inject.application.enable"
    }

    fun injectApplication(project: Project) {
        if (!project.plugins.hasPlugin("com.android.application")) {
            return
        }
        println("Jugg: project ${project.name} is android application, inject manifest task")
        val isEnable = rootProject.properties[PARAM_ENABLE] == "true"
        if (!isEnable) {
            println("Jugg: injectApplication is not enable, ignore")
            return
        }

        project.afterEvaluate {
            injectProguardKeepRulesForVariant(project)
        }
        val runtimeJarFile = getRuntimeJarFile()

        // Pre-collect variant names via androidComponents.onVariants during configuration phase.
        // onVariants must be registered before projectsEvaluated fires (AGP 9.0+ requirement).
        val variantNamesFromComponents = mutableListOf<String>()
        var hasRuntimeOnlyFallback = false
        val isOnVariantsRegistered = project.extensions.findByName("androidComponents")?.let { androidComponents ->
            invokeOnVariantsCompat(androidComponents) { variant ->
                val name = reflector(variant)["name"]?.valueString ?: return@invokeOnVariantsCompat
                variantNamesFromComponents.add(name)
                if (!tryAddRuntimeDependencyToVariant(project, variant, runtimeJarFile) && !hasRuntimeOnlyFallback) {
                    addRuntimeDependency(project, runtimeJarFile)
                    hasRuntimeOnlyFallback = true
                }
            }
        } ?: false
        if (!isOnVariantsRegistered) {
            addRuntimeDependency(project, runtimeJarFile)
        }

        rootProject.gradle.projectsEvaluated {
            // Primary path: applicationVariants reflection (AGP < 9.0).
            // Falls back to pre-collected androidComponents names (AGP 9.0+).
            val variantNames = tryGetLegacyVariantNames(project).takeIf { it.isNotEmpty() }
                ?: variantNamesFromComponents.takeIf { it.isNotEmpty() }
                ?: throw IllegalStateException(
                    "Jugg: project ${project.name} could not resolve any application variants. " +
                    "applicationVariants is not available and androidComponents fallback is empty.",
                )
            println("Jugg: project ${project.name} variants: ${variantNames.size}")
            variantNames.forEach { name -> injectManifestTaskByName(project, name) }
        }
    }


    /** Returns variant names from the legacy applicationVariants API, or empty list if unavailable (AGP 9.0+). */
    private fun tryGetLegacyVariantNames(project: Project): List<String> {
        val androidExt = reflector(project.extensions.getByName("android"))
        val variants = androidExt["applicationVariants"]?.value as? Collection<Any?>
        if (variants.isNullOrEmpty()) {
            return emptyList()
        }
        println("Jugg: project ${project.name} applicationVariants: ${variants.size}")
        return variants.mapNotNull { variant -> reflector(variant)["name"]?.valueString }
    }

    /** Adds the runtime directly to the concrete variant configuration when AGP exposes it. */
    private fun tryAddRuntimeDependencyToVariant(project: Project, variant: Any?, runtimeJarFile: File): Boolean {
        return runCatching {
            val runtimeConfiguration = reflector(variant)["runtimeConfiguration"]?.value
                as? org.gradle.api.artifacts.Configuration
                ?: return false
            project.dependencies.add(runtimeConfiguration.name, project.files(runtimeJarFile))
            println("Jugg: inject runtime into variant configuration ${runtimeConfiguration.name}")
            true
        }.getOrElse {
            println("Jugg: inject runtime into variant configuration failed, fallback to runtimeOnly: $it")
            false
        }
    }

    /** Registers a doLast hook on the manifest task identified by variant name. */
    @Suppress("DefaultLocale")
    private fun injectManifestTaskByName(project: Project, name: String) {
        val manifestTaskName = "process${name.camelCompat}Manifest"
        val manifestTask = project.tasks.findByName(manifestTaskName)
        println("Jugg inject manifestTask: $manifestTaskName, task instance: $manifestTask")
        manifestTask?.doLast {
            println("Jugg manifestTask replace application variant: $name")
            findMergedManifest(manifestTask).forEach { tryReplace(it) }
            println("Jugg manifestTask doLast finish")
        }
    }

    private fun tryReplace(mergedManifest: File) {
        if (!mergedManifest.exists()) {
            throw IllegalStateException("Jugg tryReplace: mergedManifest is null or not exists")
        }

        InitScriptManifestXmlHelper(mergedManifest).replaceApplication(
            applicationName = "com.sickworm.intellij.jugg.hotfix.BootstrapApplication",
            rawApplicationMetaDataName = "com.sickworm.intellij.jugg.hotfix.raw.application",
            appComponentFactoryName = "com.sickworm.intellij.jugg.hotfix.BootstrapAppComponentFactory",
            rawAppComponentFactoryMetaDataName = "com.sickworm.intellij.jugg.hotfix.raw.appComponentFactory",
        )
    }

    private fun getRuntimeJarFile(): File {
        // Prefer jugg.projectDir to support projects where Gradle root != IDE project dir
        val projectDir = rootProject.properties["jugg.projectDir"]?.toString()?.let { File(it) }
            ?: rootProject.rootDir
        val runtimeJarFile = JuggPathManager(projectDir).runtimeJarFilePath
        if (!runtimeJarFile.exists()) {
            throw IllegalStateException("Jugg jarDir: $runtimeJarFile not exists or has no jar files")
        }
        return runtimeJarFile
    }

    private fun addRuntimeDependency(project: Project, runtimeJarFile: File) {
        project.dependencies.add("runtimeOnly", project.files(runtimeJarFile))
    }

    private fun findMergedManifest(task: Task): List<File> {
        // task: ProcessMultiApkApplicationManifest
        val dirValue = (reflector(task)["multiApkManifestOutputDirectory"]?.value as? Property<*>)?.get()
        val mergedManifestDir: File? = (dirValue as? org.gradle.api.file.FileSystemLocation)?.asFile
        if (mergedManifestDir != null) {
            val manifestFile = findMergedManifest(mergedManifestDir)
            if (manifestFile.isNotEmpty()) {
                return manifestFile
            }
        }
        val dirValue2 = (reflector(task)["manifestOutputDirectory"]?.value as? Property<*>)?.get()
        val mergedManifestDir2: File? = (dirValue2 as? org.gradle.api.file.FileSystemLocation)?.asFile
        if (mergedManifestDir2 != null) {
            val manifestFile2 = findMergedManifest(mergedManifestDir2)
            if (manifestFile2.isNotEmpty()) {
                return manifestFile2
            }
        }

        throw IllegalStateException("Jugg mergedManifest: task is null or not exists in: multiApkManifestOutputDirectory:$mergedManifestDir or manifestOutputDirectory:$mergedManifestDir2")
    }

    private fun findMergedManifest(dir: File): List<File> {
        // ProcessMultiApkApplicationManifest
        val mergedManifest = File(dir, "AndroidManifest.xml")
        if (mergedManifest.exists()) {
            println("Jugg: use manifest file $mergedManifest")
            return listOf(mergedManifest)
        }

        // compat with split-abi
        val filesInDir = dir.listFilesRecursively()
        val guessMergedManifests = filesInDir.filter {
            it.name == "AndroidManifest.xml"
        }
        if (guessMergedManifests.isNotEmpty()) {
            println("Jugg: use guessMergedManifest $guessMergedManifests")
            return guessMergedManifests
        }
        println("Jugg: findMergedManifest failed in $dir")
        return emptyList()
    }

    private fun File.listFilesRecursively(): List<File> {
        if (!exists()) {
            return emptyList()
        }

        if (isFile) {
            return listOf(this)
        }

        return listFiles()?.flatMap {
            it.listFilesRecursively()
        }?: emptyList()
    }

    @Suppress("DefaultLocale")
    private fun injectProguardKeepRulesForVariant(project: Project) {
        val androidExt = reflector(project.extensions.getByName("android"))
        val buildTypes = androidExt["buildTypes"]
        val buildTypesValue = buildTypes?.value as? Collection<Any?>
        if (buildTypesValue.isNullOrEmpty()) {
            return
        }
        val dynamicRulesFile = project.layout.buildDirectory.file("jugg/proguard-rules.pro").get().asFile
        generateDynamicKeepRules(dynamicRulesFile)

        buildTypesValue.forEach { buildType ->
            val buildTypeReflector = reflector(buildType)
            // Check if minification is enabled
            val isMinifyEnabledValue = buildTypeReflector["isMinifyEnabled"]?.value as? Boolean
            val name = buildTypeReflector["name"]?.valueString ?: return@forEach
            var isMinifyEnabled = isMinifyEnabledValue ?: false
            if (isMinifyEnabledValue == null && name.endsWith("release", ignoreCase = true)) {
                isMinifyEnabled = true // null if not specific, and AGP regard as true
            }
            if (!isMinifyEnabled) {
                return@forEach
            }
            println("Jugg: inject proguard keep rules for buildType: $name")
            buildTypeReflector.invoke("proguardFile",
                Reflector.Value(Any::class.java, dynamicRulesFile))
        }

    }

    private fun generateDynamicKeepRules(outputFile: File) {
        outputFile.parentFile.mkdirs()

        val rules = mutableListOf<String>()

        rules.add("# ============================================================================")
        rules.add("# Jugg Dynamic Keep Rules - Auto-generated")
        rules.add("# Generated at build time to keep all Application and AppComponentFactory subclasses")
        rules.add("# ============================================================================")
        rules.add("# Keep all Application subclasses (generic rule as fallback)")
        rules.add("-keep class * extends android.app.Application { *; }")
        rules.add("-keep class * extends android.app.AppComponentFactory { *; }")
        rules.add("-keep class com.sickworm.intellij.jugg.viewhierarchy.ViewHierarchyServerLoader { public static void init(android.content.Context); }")
        // Keep the reflective adapter only when the host actually ships Compose.
        // Host discovery and Dragonfly compare these runtime class names.
        rules.add("-keepnames class androidx.compose.ui.platform.AbstractComposeView")
        rules.add("-keepnames class androidx.compose.ui.platform.AndroidComposeView")
        rules.add("-if class androidx.compose.ui.platform.AbstractComposeView")
        rules.add("-keep class com.sickworm.intellij.jugg.internal.dragonfly.compose.ComposeAdapter { public <init>(); }")
        // Dragonfly's optional Compose adapter can reference tooling types in apps without Compose.
        rules.add("-dontwarn androidx.compose.runtime.tooling.CompositionGroup")
        rules.add("-dontwarn com.sickworm.intellij.jugg.internal.dragonfly.runtime.kotlin.Metadata")
        rules.add("-dontwarn com.sickworm.intellij.jugg.internal.dragonfly.runtime.kotlin.jvm.JvmStatic")
        rules.add("-dontwarn com.sickworm.intellij.jugg.internal.dragonfly.runtime.kotlin.jvm.internal.markers.KMappedMarker")
        // The bundled runtime keeps Kotlin nullability annotations that are not shipped inside the jar
        // and may be absent from the app classpath, e.g. in a Java-only Android project.
        rules.add("-dontwarn org.jetbrains.annotations.NotNull")
        rules.add("-dontwarn org.jetbrains.annotations.Nullable")

        outputFile.writeText(rules.joinToString("\n"))
    }

}
