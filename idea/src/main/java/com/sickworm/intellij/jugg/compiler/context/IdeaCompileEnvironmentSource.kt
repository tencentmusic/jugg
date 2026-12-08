package com.sickworm.intellij.jugg.compiler.context

import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.project.Project
import com.sickworm.intellij.jugg.gradle.compile.LocalGradleCompileClient
import com.sickworm.intellij.jugg.platform.PlatformApi
import java.io.File
import java.util.Properties

/** Resolves the current IDEA Android SDK and Gradle environment on demand. */
class IdeaCompileEnvironmentSource(
    private val project: Project,
) : ICompileEnvironmentSource {
    override fun getAndroidHome(logger: Logger): File? {
        IdeaProjectModelSource.getAndroidSdkRootDir(logger)?.let { return it }

        // Fall back to project local.properties and shell/process environment when ProjectJdkTable
        // has not registered an Android SDK yet (e.g. before initial Gradle Sync or in isolated IDE runs).
        readSdkDirFromLocalProperties(logger)?.let { localSdk ->
            logger.debug("Fallback Android SDK from local.properties: $localSdk")
            return localSdk
        }

        val environment = PlatformApi.getEnvironmentVariables(logger)
        resolveValidDirectory(environment["ANDROID_HOME"])?.let { envSdk ->
            logger.debug("Fallback Android SDK from ANDROID_HOME: $envSdk")
            return envSdk
        }
        resolveValidDirectory(environment["ANDROID_SDK_ROOT"])?.let { envSdk ->
            logger.debug("Fallback Android SDK from ANDROID_SDK_ROOT: $envSdk")
            return envSdk
        }
        return null
    }

    override fun buildCompileEnv(logger: Logger): List<String> = LocalGradleCompileClient.buildCompileEnv(project, logger)

    private fun readSdkDirFromLocalProperties(logger: Logger): File? {
        val basePath = project.basePath?.takeIf { it.isNotBlank() } ?: return null
        val projectDir = File(basePath)
        val localProperties = projectDir.resolve("local.properties")
        if (!localProperties.isFile) return null
        val sdkDir = runCatching {
            val properties = Properties().apply {
                localProperties.bufferedReader(Charsets.UTF_8).use(::load)
            }
            properties.getProperty("sdk.dir")
        }.onFailure {
            logger.warn("Read Android SDK from local.properties failed.", it)
        }.getOrNull()
        return resolveValidDirectory(sdkDir, projectDir)
    }

    private fun resolveValidDirectory(path: String?, baseDir: File? = null): File? {
        val trimmed = path?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val raw = File(trimmed)
        val candidate = if (raw.isAbsolute || baseDir == null) raw else File(baseDir, trimmed)
        if (!candidate.isDirectory) return null
        return runCatching { candidate.canonicalFile }.getOrElse { candidate.absoluteFile }
    }
}
