package com.sickworm.intellij.jugg.loader

import com.sickworm.intellij.jugg.JuggManager
import com.sickworm.intellij.jugg.ai.mcp.McpJsonRpcError
import com.sickworm.intellij.jugg.ai.mcp.McpJsonRpcErrorResponse
import com.sickworm.intellij.jugg.ai.mcp.McpJsonRpcRequest
import com.sickworm.intellij.jugg.ai.mcp.McpJsonRpcResponse
import com.sickworm.intellij.jugg.ai.mcp.McpResultMapper
import com.sickworm.intellij.jugg.deploy.IDeviceAdb
import com.sickworm.intellij.jugg.deploy.IdeaDeviceAdb
import com.sickworm.intellij.jugg.deploy.api.Apk
import com.sickworm.intellij.jugg.deploy.api.Deploy
import com.sickworm.intellij.jugg.deploy.instrument.AndroidTestRunSpec
import com.sickworm.intellij.jugg.deploy.instrument.InstrumentCommandBuilder
import com.sickworm.intellij.jugg.deploy.instrument.TestFilter
import com.sickworm.intellij.jugg.ide.IJuggManagerCaller
import com.sickworm.intellij.jugg.ide.logic.IdeaPlatformApi
import com.sickworm.intellij.jugg.platform.IPlatformApi
import com.sickworm.intellij.jugg.platform.PlatformApi
import com.sickworm.intellij.jugg.project.runtime.HotUpdateLoadManifest
import com.sickworm.intellij.jugg.project.runtime.JuggGlobalPathManager
import com.sickworm.intellij.jugg.project.runtime.JuggProcessLease
import com.sickworm.intellij.jugg.server.HotUpdateBootstrapChildCaller
import com.sickworm.intellij.jugg.server.HotUpdateBridgeChildCaller
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.lang.reflect.GenericArrayType
import java.lang.reflect.Modifier
import java.lang.reflect.ParameterizedType
import java.lang.reflect.Type
import java.lang.reflect.TypeVariable
import java.lang.reflect.WildcardType
import java.nio.file.Files
import java.util.ArrayDeque

/** Guards the stable bootstrap and bridge APIs shared by the plugin and hot-update classloaders. */
class JuggHotUpdateClassLoaderArchitectureTest {

    @Test
    fun `platform bridge stays in host classloader`() {
        val bridgeRoots = listOf(
            PlatformApi::class.java,
            IPlatformApi::class.java,
            IdeaPlatformApi::class.java,
            IJuggManagerCaller::class.java,
            IJuggManagerCreator::class.java,
            AndroidTestRunSpec::class.java,
            JuggGlobalPathManager::class.java,
            JuggProcessLease::class.java,
        )
        val transitiveContractTypes = collectTransitiveBridgeTypes(bridgeRoots)
        val missingContractTypes = transitiveContractTypes
            .filterNot(::isPinnedToHostClassLoader)
            .sorted()

        assertTrue(
            "Transitive platform bridge contract types are not host loaded: $missingContractTypes",
            missingContractTypes.isEmpty(),
        )
        listOf(
            PlatformApi::class.java.name,
            IPlatformApi::class.java.name,
            IdeaPlatformApi::class.java.name,
            IDeviceAdb::class.java.name,
            Deploy::class.java.name,
            Deploy.Arch::class.java.name,
            McpJsonRpcRequest::class.java.name,
            McpJsonRpcResponse::class.java.name,
            McpJsonRpcError::class.java.name,
            AndroidTestRunSpec::class.java.name,
            TestFilter::class.java.name,
            Function0::class.java.name,
            Function1::class.java.name,
            Pair::class.java.name,
            Unit::class.java.name,
            kotlin.enums.EnumEntries::class.java.name,
        ).forEach { expectedPinned ->
            assertTrue(
                "Expected bridge class to be pinned in JuggLoader.canNotHotUpdateClass: $expectedPinned",
                isPinnedInClassList(expectedPinned),
            )
        }

        // Verify hot-updatable business classes and unrelated siblings are not over-pinned.
        listOf(
            JuggManager::class.java.name,
            JuggManagerCreator::class.java.name,
            IdeaDeviceAdb::class.java.name,
            McpResultMapper::class.java.name,
            InstrumentCommandBuilder::class.java.name,
            HotUpdateLoadManifest::class.java.name,
            Apk::class.java.name,
            McpJsonRpcErrorResponse::class.java.name,
            Function10::class.java.name,
        ).forEach { hotUpdatableClass ->
            assertFalse(
                "Hot-updatable class must not be routed to origin classloader: $hotUpdatableClass",
                JuggLoader.shouldUseOriginClassLoader(hotUpdatableClass),
            )
        }
        assertTrue(JuggLoader.shouldUseOriginClassLoader("${IDeviceAdb::class.java.name}\$DefaultImpls"))
        assertTrue(JuggLoader.shouldUseOriginClassLoader("${JuggProcessLease::class.java.name}\$Companion"))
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
    fun `child runtime links IDeviceAdb transitive types without LinkageError`() {
        val parentClassLoader = JuggLoader::class.java.classLoader
        val childClassesDir = Files.createTempDirectory("jugg-hot-update-device-bridge").toFile()
        copyClassAndNested(HotUpdateBridgeChildCaller::class.java, childClassesDir)
        copyClass(Deploy::class.java, childClassesDir)
        copyClass(Deploy.Arch::class.java, childClassesDir)
        copyClass(Function0::class.java, childClassesDir)
        copyClass(Function1::class.java, childClassesDir)
        copyClass(kotlin.Function::class.java, childClassesDir)
        copyClass(Unit::class.java, childClassesDir)
        copyClass(kotlin.enums.EnumEntries::class.java, childClassesDir)
        copyClass(kotlin.jvm.internal.markers.KMappedMarker::class.java, childClassesDir)
        try {
            JuggPriorityURLClassLoader(
                arrayOf(childClassesDir.toURI().toURL()),
                parentClassLoader,
                ::isPinnedToHostClassLoader,
            ).use { childClassLoader ->
                val callerClass = childClassLoader.loadClass(HotUpdateBridgeChildCaller::class.java.name)
                assertSame(childClassLoader, callerClass.classLoader)
                val caller = callerClass.getConstructor().newInstance()
                val arch = callerClass.getMethod("callGetDeployArch").invoke(caller)
                assertSame(Deploy.Arch.ARCH_64_BIT, arch)
                val exitCode = callerClass.getMethod("callExecAdbShellCmdStreaming").invoke(caller)
                assertEquals(0, exitCode)

                assertSame(Deploy::class.java, childClassLoader.loadClass(Deploy::class.java.name))
                assertSame(Deploy.Arch::class.java, childClassLoader.loadClass(Deploy.Arch::class.java.name))
                assertSame(Function0::class.java, childClassLoader.loadClass(Function0::class.java.name))
                assertSame(Unit::class.java, childClassLoader.loadClass(Unit::class.java.name))
                assertSame(
                    kotlin.enums.EnumEntries::class.java,
                    childClassLoader.loadClass(kotlin.enums.EnumEntries::class.java.name),
                )
            }
        } finally {
            childClassesDir.deleteRecursively()
        }
    }

    @Test
    fun `child runtime links McpJsonRpcError and TestFilter without LinkageError`() {
        val parentClassLoader = JuggLoader::class.java.classLoader
        val childClassesDir = Files.createTempDirectory("jugg-hot-update-mcp-test-bridge").toFile()
        copyClassAndNested(HotUpdateBridgeChildCaller::class.java, childClassesDir)
        copyClassAndNested(McpResultMapper::class.java, childClassesDir)
        copyClassAndNested(InstrumentCommandBuilder::class.java, childClassesDir)
        copyClass(McpJsonRpcError::class.java, childClassesDir)
        copyClass(McpJsonRpcErrorResponse::class.java, childClassesDir)
        copyClass(TestFilter::class.java, childClassesDir)
        copyClass(Pair::class.java, childClassesDir)
        try {
            JuggPriorityURLClassLoader(
                arrayOf(childClassesDir.toURI().toURL()),
                parentClassLoader,
                ::isPinnedToHostClassLoader,
            ).use { childClassLoader ->
                val callerClass = childClassLoader.loadClass(HotUpdateBridgeChildCaller::class.java.name)
                assertSame(childClassLoader, callerClass.classLoader)
                val caller = callerClass.getConstructor().newInstance()

                val response = callerClass.getMethod("createMcpJsonRpcErrorResponse").invoke(caller) as McpJsonRpcResponse
                assertEquals(-32600, response.error?.code)
                assertEquals("bad request", response.error?.message)

                val spec = AndroidTestRunSpec(
                    testClass = null,
                    testMethod = null,
                    testFilters = listOf(TestFilter("com.example.FooTest", "bar")),
                    extraArgs = listOf("k" to "v"),
                )
                val command = callerClass.getMethod("buildInstrumentCommand", AndroidTestRunSpec::class.java)
                    .invoke(caller, spec) as String
                assertEquals(
                    "am instrument -w -r -e class com.example.FooTest#bar -e k v com.example.test/com.example.Runner",
                    command,
                )

                assertSame(McpJsonRpcError::class.java, childClassLoader.loadClass(McpJsonRpcError::class.java.name))
                assertSame(TestFilter::class.java, childClassLoader.loadClass(TestFilter::class.java.name))
                assertSame(Pair::class.java, childClassLoader.loadClass(Pair::class.java.name))
                assertSame(
                    childClassLoader,
                    childClassLoader.loadClass(McpJsonRpcErrorResponse::class.java.name).classLoader,
                )
                assertSame(childClassLoader, childClassLoader.loadClass(McpResultMapper::class.java.name).classLoader)
                assertSame(
                    childClassLoader,
                    childClassLoader.loadClass(InstrumentCommandBuilder::class.java.name).classLoader,
                )
            }
        } finally {
            childClassesDir.deleteRecursively()
        }
    }

    private fun isPinnedToHostClassLoader(className: String): Boolean {
        return JuggLoader.shouldUseOriginClassLoader(className)
    }

    private fun isPinnedInClassList(className: String): Boolean {
        return JuggLoader.canNotHotUpdateClass.any { pinned ->
            className == pinned || className.startsWith("$pinned\$")
        }
    }

    private fun collectTransitiveBridgeTypes(roots: List<Class<*>>): Set<String> {
        val visited = linkedSetOf<Class<*>>()
        val visitedTypes = hashSetOf<Type>()
        val queue = ArrayDeque<Class<*>>()

        fun enqueueClass(rawType: Class<*>) {
            val component = componentType(rawType)
            if (component.isPrimitive || component == Void.TYPE) return
            if (!isBridgeManagedPackage(component.name)) return
            if (visited.add(component)) {
                queue.add(component)
            }
        }

        fun enqueueType(type: Type?) {
            if (type == null || !visitedTypes.add(type)) return
            when (type) {
                is Class<*> -> enqueueClass(type)
                is ParameterizedType -> {
                    enqueueType(type.rawType)
                    enqueueType(type.ownerType)
                    type.actualTypeArguments.forEach(::enqueueType)
                }
                is GenericArrayType -> enqueueType(type.genericComponentType)
                is WildcardType -> {
                    type.upperBounds.forEach(::enqueueType)
                    type.lowerBounds.forEach(::enqueueType)
                }
                is TypeVariable<*> -> type.bounds.forEach(::enqueueType)
            }
        }

        roots.forEach(::enqueueClass)
        while (queue.isNotEmpty()) {
            val current = queue.removeFirst()
            enqueueType(current.genericSuperclass)
            current.genericInterfaces.forEach(::enqueueType)
            current.declaringClass?.let(::enqueueClass)
            current.declaredClasses
                .filter { Modifier.isPublic(it.modifiers) || Modifier.isProtected(it.modifiers) }
                .forEach(::enqueueClass)
            current.declaredFields
                .filter { (Modifier.isPublic(it.modifiers) || Modifier.isProtected(it.modifiers)) && !it.isSynthetic }
                .forEach { enqueueType(it.genericType) }
            current.declaredConstructors
                .filter { Modifier.isPublic(it.modifiers) || Modifier.isProtected(it.modifiers) }
                .forEach { ctor ->
                    ctor.genericParameterTypes.forEach(::enqueueType)
                    ctor.genericExceptionTypes.forEach(::enqueueType)
                }
            current.methods.forEach { method ->
                enqueueType(method.genericReturnType)
                method.genericParameterTypes.forEach(::enqueueType)
                method.genericExceptionTypes.forEach(::enqueueType)
            }
            current.declaredMethods
                .filter { Modifier.isPublic(it.modifiers) || Modifier.isProtected(it.modifiers) }
                .forEach { method ->
                    enqueueType(method.genericReturnType)
                    method.genericParameterTypes.forEach(::enqueueType)
                    method.genericExceptionTypes.forEach(::enqueueType)
                }
        }

        return visited.map(Class<*>::getName).toSet()
    }

    private fun isBridgeManagedPackage(className: String): Boolean {
        return className.startsWith(JUGG_PACKAGE_PREFIX) || className.startsWith(KOTLIN_PACKAGE_PREFIX)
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

    private fun copyClassAndNested(type: Class<*>, targetRoot: File) {
        copyClass(type, targetRoot)
        val resourcePath = type.name.replace('.', '/') + ".class"
        val url = type.classLoader.getResource(resourcePath) ?: return
        val nestedPrefix = "${resourcePath.removeSuffix(".class")}$"
        when (url.protocol) {
            "file" -> {
                val classFile = File(url.toURI())
                val filePrefix = "${classFile.nameWithoutExtension}$"
                val targetDir = targetRoot.resolve(resourcePath).parentFile
                classFile.parentFile.listFiles { _, name ->
                    name.startsWith(filePrefix) && name.endsWith(".class")
                }?.forEach { nested ->
                    nested.copyTo(targetDir.resolve(nested.name), overwrite = true)
                }
            }
            "jar" -> {
                val jarPath = url.path.substringBefore("!/")
                val jarFile = File(java.net.URI(jarPath))
                java.util.jar.JarFile(jarFile).use { jar ->
                    jar.entries().asSequence()
                        .filter { !it.isDirectory && it.name.startsWith(nestedPrefix) && it.name.endsWith(".class") }
                        .forEach { entry ->
                            val target = targetRoot.resolve(entry.name)
                            target.parentFile.mkdirs()
                            jar.getInputStream(entry).use { input ->
                                target.outputStream().use(input::copyTo)
                            }
                        }
                }
            }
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
        const val KOTLIN_PACKAGE_PREFIX = "kotlin."
    }
}
