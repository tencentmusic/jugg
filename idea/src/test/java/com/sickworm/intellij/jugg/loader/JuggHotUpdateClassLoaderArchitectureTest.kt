package com.sickworm.intellij.jugg.loader

import com.intellij.openapi.application.Application
import com.intellij.openapi.application.ApplicationInfo
import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.util.BuildNumber
import com.sickworm.intellij.jugg.project.runtime.HotUpdateLoadManifest
import com.sickworm.intellij.jugg.project.runtime.RuntimeInfo
import com.sickworm.intellij.jugg.ide.logic.IdeaPlatformApi
import com.sickworm.intellij.jugg.platform.IPlatformApi
import com.sickworm.intellij.jugg.platform.PlatformApi
import com.sickworm.intellij.jugg.runtime.PluginInfoReader
import com.sickworm.intellij.jugg.server.HotUpdateBootstrapChildCaller
import com.sickworm.intellij.jugg.server.HotUpdateRuntimeInfoChildCaller
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.Mockito.mockStatic
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import java.io.File
import java.lang.reflect.Modifier
import java.net.URI
import java.net.URLClassLoader
import java.nio.file.Files
import java.util.jar.JarEntry
import java.util.jar.JarFile
import java.util.jar.JarOutputStream

/** Guards the stable bootstrap API shared by the plugin and hot-update classloaders. */
class JuggHotUpdateClassLoaderArchitectureTest {

    @Test
    fun `platform bridge stays in host classloader`() {
        val missingContractTypes = IPlatformApi::class.java.methods
            .flatMap { method -> listOf(method.returnType) + method.parameterTypes }
            .map(::componentType)
            .filter { it.name.startsWith(JUGG_PACKAGE_PREFIX) }
            .filterNot { classType -> JuggLoader.canNotHotUpdateClass.any { classType.name.startsWith(it) } }
            .map(Class<*>::getName)

        assertTrue("Platform bridge contract types are not host loaded: $missingContractTypes", missingContractTypes.isEmpty())
        assertTrue(JuggLoader.canNotHotUpdateClass.any { PlatformApi::class.java.name.startsWith(it) })
        assertTrue(JuggLoader.canNotHotUpdateClass.any { IPlatformApi::class.java.name.startsWith(it) })
        assertTrue(JuggLoader.canNotHotUpdateClass.any { IdeaPlatformApi::class.java.name.startsWith(it) })
    }

    @Test
    fun `bootstrap API only exposes platform classes`() {
        val leakedTypes = JuggHotUpdateBootstrap::class.java.declaredMethods
            .filter { Modifier.isPublic(it.modifiers) || Modifier.isProtected(it.modifiers) }
            .flatMap { method ->
                (listOf(method.returnType) + method.parameterTypes).map { type -> method.name to type }
            }
            .filterNot { (_, type) -> isPlatformType(type) }
            .map { (methodName, type) -> "$methodName: ${type.name}" }

        assertTrue("Bootstrap API leaks hot-update types: $leakedTypes", leakedTypes.isEmpty())
    }

    @Test
    fun `child runtime can call bootstrap without linking hot update types`() {
        val parentClassLoader = JuggHotUpdateBootstrap::class.java.classLoader
        val childClassesDir = Files.createTempDirectory("jugg-hot-update-child-classes").toFile()
        copyClass(HotUpdateBootstrapChildCaller::class.java, childClassesDir)
        copyClass(HotUpdateLoadManifest::class.java, childClassesDir)
        try {
            JuggPriorityURLClassLoader(
                arrayOf(childClassesDir.toURI().toURL()),
                parentClassLoader,
            ) { className -> className == JuggHotUpdateBootstrap::class.java.name }.use { childClassLoader ->
                val childManifestClass = childClassLoader.loadClass(HotUpdateLoadManifest::class.java.name)
                assertNotSame(HotUpdateLoadManifest::class.java, childManifestClass)
                val callerClass = childClassLoader.loadClass(HotUpdateBootstrapChildCaller::class.java.name)
                assertSame(childClassLoader, callerClass.classLoader)
                callerClass.getMethod("activeJarFileNames").invoke(callerClass.getConstructor().newInstance())
            }
        } finally {
            childClassesDir.deleteRecursively()
        }
    }

    @Test
    fun `host-pinned IdeaPlatformApi returns hot-updated runtime version and buildTime`() {
        val parentClassLoader = IdeaPlatformApi::class.java.classLoader
        val tempDir = Files.createTempDirectory("jugg-hot-update-runtime-info").toFile()
        val hotUpdateJar = tempDir.resolve("jugg-hot-update.jar")
        createHotUpdateJar(
            targetJar = hotUpdateJar,
            manifestContent = "Version: 4.0.99\nCompile-Timestamp: 20261205999999\n",
            classes = listOf(PluginInfoReader::class.java, HotUpdateRuntimeInfoChildCaller::class.java),
        )
        val loader = JuggLoader(mock<Project>(), tempDir)
        val previousPlatformApi = runCatching { PlatformApi.impl }.getOrNull()
        var childClassLoader: ClassLoader? = null
        try {
            withMockApplicationInfo {
                childClassLoader = loader.resolveActiveClassLoader(arrayOf(hotUpdateJar.name), tempDir)
                val activeClassLoader = checkNotNull(childClassLoader)
                assertSame(activeClassLoader, JuggLoader.getClassLoader())

                val childPluginInfoReader = activeClassLoader.loadClass(PluginInfoReader::class.java.name)
                assertNotSame(PluginInfoReader::class.java, childPluginInfoReader)
                assertSame(parentClassLoader, activeClassLoader.loadClass(IdeaPlatformApi::class.java.name).classLoader)

                val callerClass = activeClassLoader.loadClass(HotUpdateRuntimeInfoChildCaller::class.java.name)
                assertSame(activeClassLoader, callerClass.classLoader)
                val caller = callerClass.getConstructor().newInstance()

                assertEquals("4.0.99", callerClass.getMethod("pluginVersionFromChildClassLoader").invoke(caller))
                assertEquals("20261205999999", callerClass.getMethod("compileTimestampFromChildClassLoader").invoke(caller))

                val runtimeInfo = callerClass.getMethod("initPlatformApiAndGetRuntimeInfo").invoke(caller) as RuntimeInfo
                assertEquals("idea", runtimeInfo.runtimeType)
                assertEquals("4.0.99", runtimeInfo.runtimeVersion)
                assertEquals("20261205999999", runtimeInfo.buildTime)

                // Switching back to embedded mode must refresh runtimeInfo on the same host-pinned IdeaPlatformApi.
                assertSame(parentClassLoader, loader.resolveActiveClassLoader(emptyArray(), tempDir))
                assertSame(parentClassLoader, JuggLoader.getClassLoader())
                val embeddedRuntimeInfo = PlatformApi.getRuntimeInfo()
                assertEquals(PluginInfoReader.getPluginVersion(), embeddedRuntimeInfo.runtimeVersion)
                assertEquals(PluginInfoReader.getPluginCompileTimestamp(), embeddedRuntimeInfo.buildTime)
            }
        } finally {
            loader.resolveActiveClassLoader(emptyArray(), tempDir)
            (childClassLoader as? URLClassLoader)?.close()
            if (previousPlatformApi != null) {
                PlatformApi.impl = previousPlatformApi
            }
            tempDir.deleteRecursively()
        }
    }

    private fun createHotUpdateJar(targetJar: File, manifestContent: String?, classes: List<Class<*>>) {
        JarOutputStream(targetJar.outputStream()).use { jar ->
            if (manifestContent != null) {
                jar.putNextEntry(JarEntry("META-INF/JUGG_PLUGIN_INFO.MF"))
                jar.write(manifestContent.toByteArray())
                jar.closeEntry()
            }
            val addedEntries = mutableSetOf<String>()
            classes.forEach { type ->
                addClassAndInnerClasses(type, jar, addedEntries)
            }
        }
    }

    private fun addClassAndInnerClasses(type: Class<*>, jar: JarOutputStream, addedEntries: MutableSet<String>) {
        val basePath = type.name.replace('.', '/')
        val primaryEntry = "$basePath.class"
        val innerPrefix = "$basePath$"
        val resourceUrl = checkNotNull(type.classLoader.getResource(primaryEntry)) {
            "Class resource not found: $primaryEntry"
        }
        if (resourceUrl.protocol == "jar") {
            val sourceJarFile = File(URI(resourceUrl.path.substringBefore("!/")))
            JarFile(sourceJarFile).use { sourceJar ->
                sourceJar.entries().asSequence()
                    .filter { entry ->
                        !entry.isDirectory && (entry.name == primaryEntry || (entry.name.startsWith(innerPrefix) && entry.name.endsWith(".class")))
                    }
                    .forEach { entry ->
                        if (addedEntries.add(entry.name)) {
                            jar.putNextEntry(JarEntry(entry.name))
                            sourceJar.getInputStream(entry).use { it.copyTo(jar) }
                            jar.closeEntry()
                        }
                    }
            }
        } else {
            val classFile = File(resourceUrl.toURI())
            val packageDir = classFile.parentFile
            val packagePrefix = basePath.substringBeforeLast('/', "")
            val simpleName = type.simpleName
            packageDir.listFiles()
                .orEmpty()
                .filter { file ->
                    file.isFile && (file.name == "$simpleName.class" || (file.name.startsWith("$simpleName$") && file.name.endsWith(".class")))
                }
                .forEach { file ->
                    val entryName = if (packagePrefix.isEmpty()) file.name else "$packagePrefix/${file.name}"
                    if (addedEntries.add(entryName)) {
                        jar.putNextEntry(JarEntry(entryName))
                        file.inputStream().use { it.copyTo(jar) }
                        jar.closeEntry()
                    }
                }
        }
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

    private fun copyClass(type: Class<*>, targetRoot: File) {
        val resourcePath = type.name.replace('.', '/') + ".class"
        val target = targetRoot.resolve(resourcePath)
        target.parentFile.mkdirs()
        type.classLoader.getResourceAsStream(resourcePath).use { input ->
            checkNotNull(input) { "Class resource not found: $resourcePath" }
            target.outputStream().use(input::copyTo)
        }
    }

    private fun isPlatformType(type: Class<*>): Boolean {
        if (type.isPrimitive || type == Void.TYPE) return true
        if (type.isArray) return isPlatformType(type.componentType)
        return type.classLoader == null
    }

    private fun componentType(type: Class<*>): Class<*> {
        var componentType = type
        while (componentType.isArray) {
            componentType = componentType.componentType
        }
        return componentType
    }

    private companion object {
        const val JUGG_PACKAGE_PREFIX = "com.sickworm.intellij.jugg."
    }
}
