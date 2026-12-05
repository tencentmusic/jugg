package com.sickworm.intellij.jugg.runtime

import java.util.jar.Manifest

/**
 * PluginInfoReader reads plugin metadata from `META-INF/JUGG_PLUGIN_INFO.MF`.
 */
object PluginInfoReader {

    private const val MANIFEST_RESOURCE_PATH = "META-INF/JUGG_PLUGIN_INFO.MF"
    private const val ATTR_VERSION = "Version"
    private const val ATTR_COMPILE_TIMESTAMP = "Compile-Timestamp"
    private const val UNKNOWN_VERSION = "unknown"

    private val juggPluginInfoManifest: Manifest? by lazy {
        readManifest(PluginInfoReader::class.java.classLoader)
    }

    fun readManifest(classLoader: ClassLoader): Manifest? {
        return classLoader.getResourceAsStream(MANIFEST_RESOURCE_PATH)?.use(::Manifest)
    }

    fun getPluginCompileInfo(): String {
        val stringBuilder = StringBuilder()
        if (juggPluginInfoManifest == null) {
            stringBuilder.append("juggPluginInfoManifest not found")
        } else if (juggPluginInfoManifest?.mainAttributes.isNullOrEmpty()) {
            stringBuilder.append("juggPluginInfoManifest.mainAttributes not found")
        }
        juggPluginInfoManifest?.mainAttributes?.forEach {
            stringBuilder.append("${it.key}: ${it.value}, ")
        }
        return stringBuilder.toString()
    }

    fun getPluginVersion(): String {
        return getPluginVersion(juggPluginInfoManifest)
    }

    fun getPluginVersion(classLoader: ClassLoader): String {
        return getPluginVersion(readManifest(classLoader))
    }

    fun getPluginVersion(manifest: Manifest?): String {
        return manifest?.mainAttributes?.getValue(ATTR_VERSION)?.takeIf { it.isNotBlank() } ?: UNKNOWN_VERSION
    }

    fun getPluginCompileTimestamp(): String {
        return getPluginCompileTimestamp(juggPluginInfoManifest)
    }

    fun getPluginCompileTimestamp(classLoader: ClassLoader): String {
        return getPluginCompileTimestamp(readManifest(classLoader))
    }

    fun getPluginCompileTimestamp(manifest: Manifest?): String {
        return manifest?.mainAttributes?.getValue(ATTR_COMPILE_TIMESTAMP).orEmpty()
    }
}
