package com.sickworm.intellij.jugg.ide.logic

import com.intellij.openapi.application.Application
import com.intellij.openapi.application.ApplicationInfo
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.externalSystem.service.execution.ExternalSystemJdkUtil
import com.intellij.openapi.module.ModuleManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.projectRoots.Sdk
import com.intellij.openapi.util.BuildNumber
import com.intellij.util.EnvironmentUtil
import com.sickworm.intellij.jugg.loader.JuggLoader
import com.sickworm.intellij.jugg.runtime.PluginInfoReader
import org.jetbrains.plugins.gradle.settings.GradleProjectSettings
import org.jetbrains.plugins.gradle.settings.GradleSettings
import org.junit.Assert.assertEquals
import org.junit.Test
import org.mockito.Mockito.mockStatic
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import java.io.File
import java.net.URLClassLoader
import java.nio.file.Files
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream

class IdeaPlatformApiTest {

    @Test
    fun `uses configured Gradle JVM when modules do not expose a Java SDK`() {
        val project = mock<Project>()
        val logger = mock<Logger>()
        val application = mock<Application>()
        val applicationInfo = mock<ApplicationInfo>()
        val moduleManager = mock<ModuleManager>()
        val gradleSettings = mock<GradleSettings>()
        val gradleJdk = mock<Sdk>()
        val linkedProjectSettings = GradleProjectSettings().apply {
            externalProjectPath = "/project"
            gradleJvm = "jbr-17"
        }

        whenever(project.basePath).thenReturn("/project")
        whenever(project.getService(ModuleManager::class.java)).thenReturn(moduleManager)
        whenever(project.getService(GradleSettings::class.java)).thenReturn(gradleSettings)
        whenever(application.getService(ApplicationInfo::class.java)).thenReturn(applicationInfo)
        whenever(applicationInfo.fullApplicationName).thenReturn("Android Studio")
        whenever(applicationInfo.build).thenReturn(BuildNumber.fromString("AI-223.7571.182"))
        whenever(applicationInfo.apiVersion).thenReturn("AI-223.7571.182")
        whenever(moduleManager.modules).thenReturn(emptyArray())
        whenever(gradleSettings.linkedProjectsSettings).thenReturn(listOf(linkedProjectSettings))
        whenever(gradleJdk.homePath).thenReturn("/ide/jbr-17")

        mockStatic(ApplicationManager::class.java).use { applicationManager ->
            applicationManager.`when`<Application> { ApplicationManager.getApplication() }
                .thenReturn(application)
            mockStatic(ExternalSystemJdkUtil::class.java).use { jdkUtil ->
                jdkUtil.`when`<Sdk> { ExternalSystemJdkUtil.getJdk(project, "jbr-17") }
                    .thenReturn(gradleJdk)

                val result = IdeaPlatformApi().getGradleJdkPath(project, logger)

                assertEquals("/ide/jbr-17", result)
            }
        }
    }

    @Test
    fun `falls back to host java home when gradle JVM and module SDKs are unavailable`() {
        val project = mock<Project>()
        val logger = mock<Logger>()
        val application = mock<Application>()
        val applicationInfo = mock<ApplicationInfo>()
        val moduleManager = mock<ModuleManager>()
        val gradleSettings = mock<GradleSettings>()

        whenever(project.basePath).thenReturn("/project")
        whenever(project.getService(ModuleManager::class.java)).thenReturn(moduleManager)
        whenever(project.getService(GradleSettings::class.java)).thenReturn(gradleSettings)
        whenever(application.getService(ApplicationInfo::class.java)).thenReturn(applicationInfo)
        whenever(applicationInfo.fullApplicationName).thenReturn("Android Studio")
        whenever(applicationInfo.build).thenReturn(BuildNumber.fromString("AI-223.7571.182"))
        whenever(applicationInfo.apiVersion).thenReturn("AI-223.7571.182")
        whenever(moduleManager.modules).thenReturn(emptyArray())
        whenever(gradleSettings.linkedProjectsSettings).thenReturn(emptyList())

        mockStatic(ApplicationManager::class.java).use { applicationManager ->
            applicationManager.`when`<Application> { ApplicationManager.getApplication() }
                .thenReturn(application)
            mockStatic(EnvironmentUtil::class.java).use { envUtil ->
                envUtil.`when`<Map<String, String>> { EnvironmentUtil.getEnvironmentMap() }
                    .thenReturn(emptyMap())
                val result = IdeaPlatformApi().getGradleJdkPath(project, logger)
                val expected = System.getenv("JAVA_HOME")?.takeIf { it.isNotBlank() }
                    ?: System.getProperty("java.home")
                assertEquals(expected, result)
            }
        }
    }

    @Test
    fun `getRuntimeInfo reads hot-updated manifest from active classloader and refreshes on reload`() {
        val tempDir = Files.createTempDirectory("idea-platform-api-runtime-info").toFile()
        val firstJar = createManifestJar(
            tempDir.resolve("hot-update-1.jar"),
            "Version: 4.0.99\nCompile-Timestamp: 20261205999999\n",
        )
        val secondJar = createManifestJar(
            tempDir.resolve("hot-update-2.jar"),
            "Version: 4.0.100\nCompile-Timestamp: 20261206000001\n",
        )
        val loader = JuggLoader(mock<Project>(), tempDir)
        var firstClassLoader: ClassLoader? = null
        var secondClassLoader: ClassLoader? = null
        try {
            withMockApplicationInfo {
                val api = IdeaPlatformApi()
                firstClassLoader = loader.resolveActiveClassLoader(arrayOf(firstJar.name), tempDir)

                val firstInfo = api.getRuntimeInfo()
                assertEquals("idea", firstInfo.runtimeType)
                assertEquals("4.0.99", firstInfo.runtimeVersion)
                assertEquals("20261205999999", firstInfo.buildTime)

                secondClassLoader = loader.resolveActiveClassLoader(arrayOf(secondJar.name), tempDir)

                val secondInfo = api.getRuntimeInfo()
                assertEquals("idea", secondInfo.runtimeType)
                assertEquals("4.0.100", secondInfo.runtimeVersion)
                assertEquals("20261206000001", secondInfo.buildTime)
            }
        } finally {
            loader.resolveActiveClassLoader(emptyArray(), tempDir)
            (firstClassLoader as? URLClassLoader)?.close()
            (secondClassLoader as? URLClassLoader)?.close()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `getRuntimeInfo falls back to origin classloader manifest when active classloader omits it`() {
        val tempDir = Files.createTempDirectory("idea-platform-api-fallback").toFile()
        val emptyJar = createManifestJar(tempDir.resolve("hot-update-no-manifest.jar"), manifestContent = null)
        val originClassLoader = IdeaPlatformApi::class.java.classLoader
        val loader = JuggLoader(mock<Project>(), tempDir)
        var childClassLoader: ClassLoader? = null
        try {
            withMockApplicationInfo {
                childClassLoader = loader.resolveActiveClassLoader(arrayOf(emptyJar.name), tempDir)

                val runtimeInfo = IdeaPlatformApi().getRuntimeInfo()
                assertEquals("idea", runtimeInfo.runtimeType)
                assertEquals(PluginInfoReader.getPluginVersion(originClassLoader), runtimeInfo.runtimeVersion)
                assertEquals(PluginInfoReader.getPluginCompileTimestamp(originClassLoader), runtimeInfo.buildTime)
            }
        } finally {
            loader.resolveActiveClassLoader(emptyArray(), tempDir)
            (childClassLoader as? URLClassLoader)?.close()
            tempDir.deleteRecursively()
        }
    }

    private fun createManifestJar(targetJar: File, manifestContent: String?): File {
        JarOutputStream(targetJar.outputStream()).use { jar ->
            if (manifestContent != null) {
                jar.putNextEntry(JarEntry("META-INF/JUGG_PLUGIN_INFO.MF"))
                jar.write(manifestContent.toByteArray())
                jar.closeEntry()
            } else {
                jar.putNextEntry(JarEntry("placeholder.txt"))
                jar.write("empty".toByteArray())
                jar.closeEntry()
            }
        }
        return targetJar
    }

    private fun withMockApplicationInfo(block: () -> Unit) {
        val application = mock<Application>()
        val applicationInfo = mock<ApplicationInfo>()
        whenever(application.getService(ApplicationInfo::class.java)).thenReturn(applicationInfo)
        whenever(applicationInfo.fullApplicationName).thenReturn("Android Studio")
        whenever(applicationInfo.build).thenReturn(BuildNumber.fromString("AI-223.7571.182"))
        whenever(applicationInfo.apiVersion).thenReturn("AI-223.7571.182")
        mockStatic(ApplicationManager::class.java).use { applicationManager ->
            applicationManager.`when`<Application> { ApplicationManager.getApplication() }
                .thenReturn(application)
            block()
        }
    }
}
