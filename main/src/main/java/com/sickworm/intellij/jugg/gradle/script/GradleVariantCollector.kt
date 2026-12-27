package com.sickworm.intellij.jugg.gradle.script

import com.sickworm.intellij.jugg.project.info.Variant
import org.gradle.api.Project

private val variantCollectorKey = "com.sickworm.intellij.jugg.collectedVariants"

/** Collects Android variants during configuration for AGP versions without legacy variant APIs. */
fun registerAndroidComponentsVariants(rootProject: Project, project: Project) {
    val androidComponents = project.extensions.findByName("androidComponents") ?: return
    val registered = invokeOnVariantsCompat(androidComponents) { variant ->
        val variantInfo = reflector(variant)
        val name = variantInfo["name"]?.valueString ?: return@invokeOnVariantsCompat
        // Main variants implement com.android.build.api.variant.CanMinifyCode; the read is
        // best-effort and stays null when the running AGP does not expose the flag.
        val minifyEnabled = variantInfo["isMinifyEnabled"]?.value as? Boolean
        val signingConfigName = resolveVariantSigningConfigName(project, variantInfo)
        val variants = getOrCreateCollectedVariants(rootProject).getOrPut(project.path) { mutableListOf() }
        if (variants.none { it.name == name }) {
            variants.add(Variant(
                name = name,
                signingConfigName = signingConfigName,
                minSdkVersion = variantInfo["minSdk"]["apiLevel"]?.valueString,
                minifyEnabled = minifyEnabled
            ))
        }
    }
    if (!registered) {
        println("Jugg: androidComponents.onVariants unavailable for ${project.path}, use legacy variants fallback.")
    }
}

private fun resolveVariantSigningConfigName(project: Project, variantInfo: Reflector): String? {
    val androidExtObj = project.extensions.findByName("android") ?: return null
    val androidExt = reflector(androidExtObj)

    val buildTypeName = variantInfo["buildType"]?.valueString
    if (buildTypeName != null) {
        val buildTypes = androidExt["buildTypes"]?.value as? Collection<*>
        buildTypes?.forEach { obj ->
            val buildType = reflector(obj)
            if (buildType["name"]?.valueString == buildTypeName) {
                buildType["signingConfig"]["name"]?.valueString?.let { return it }
            }
        }
    }

    val flavorNames = (variantInfo["productFlavors"]?.value as? Collection<*>)?.mapNotNull { entry ->
        when (entry) {
            is Pair<*, *> -> entry.second?.toString()
            else -> reflector(entry)["second"]?.valueString
        }
    }
    if (!flavorNames.isNullOrEmpty()) {
        val productFlavors = androidExt["productFlavors"]?.value as? Collection<*>
        flavorNames.forEach { flavorName ->
            productFlavors?.forEach { obj ->
                val flavor = reflector(obj)
                if (flavor["name"]?.valueString == flavorName) {
                    flavor["signingConfig"]["name"]?.valueString?.let { return it }
                }
            }
        }
    }

    return androidExt["defaultConfig"]["signingConfig"]["name"]?.valueString
}

/** Returns variants collected for one Gradle project without retaining AGP variant instances. */
fun getCollectedAndroidVariants(rootProject: Project, project: Project): List<Variant> {
    val extra = rootProject.extensions.extraProperties
    if (!extra.has(variantCollectorKey)) {
        return emptyList()
    }
    @Suppress("UNCHECKED_CAST")
    val variants = extra.get(variantCollectorKey) as? Map<String, List<Variant>> ?: return emptyList()
    return variants[project.path] ?: emptyList()
}

/** Registers an all-variants callback across Android Components API versions. */
fun invokeOnVariantsCompat(androidComponents: Any, callback: (Any?) -> Unit): Boolean {
    return try {
        val method = androidComponents::class.java.methods.firstOrNull { method ->
            method.name == "onVariants" && method.parameterCount == 2 && method.parameterTypes[1].isInterface
        } ?: return false
        val actionInterface = method.parameterTypes[1]
        val proxy = java.lang.reflect.Proxy.newProxyInstance(
            actionInterface.classLoader,
            arrayOf(actionInterface),
        ) { _, _, args ->
            callback(args?.firstOrNull())
            null
        }
        val selector = androidComponents::class.java.getMethod("selector").invoke(androidComponents)
        method.invoke(androidComponents, selector, proxy)
        true
    } catch (e: Throwable) {
        println("Jugg: register androidComponents.onVariants failed: $e")
        false
    }
}

@Suppress("UNCHECKED_CAST")
private fun getOrCreateCollectedVariants(rootProject: Project): MutableMap<String, MutableList<Variant>> {
    val extra = rootProject.extensions.extraProperties
    val existing = if (extra.has(variantCollectorKey)) extra.get(variantCollectorKey) else null
    if (existing is MutableMap<*, *>) {
        return existing as MutableMap<String, MutableList<Variant>>
    }
    val variants = mutableMapOf<String, MutableList<Variant>>()
    extra.set(variantCollectorKey, variants)
    return variants
}
