package com.sickworm.intellij.jugg.loader

import com.intellij.openapi.project.Project
import com.sickworm.intellij.jugg.deploy.instrument.AndroidTestRunSpec
import com.sickworm.intellij.jugg.ide.*
import com.sickworm.intellij.jugg.ide.logic.IdeaPlatformApi
import com.sickworm.intellij.jugg.platform.IPlatformApi
import com.sickworm.intellij.jugg.platform.PlatformApi
import com.sickworm.intellij.jugg.project.runtime.JuggGlobalPathManager
import com.sickworm.intellij.jugg.project.runtime.JuggProcessLease
import java.io.File
import java.lang.reflect.GenericArrayType
import java.lang.reflect.Modifier
import java.lang.reflect.ParameterizedType
import java.lang.reflect.Proxy
import java.lang.reflect.Type
import java.lang.reflect.TypeVariable
import java.lang.reflect.WildcardType
import java.util.ArrayDeque

/**
 * Init JuggManager by loading Jugg classes from JAR files.
 * Supports hot update.
 */
class JuggLoader(val project: Project, val projectDir: File) {

    var juggManager: IJuggManagerCaller? = null
        private set
    private var juggManagerCreator: IJuggManagerCreator? = null

    fun init() {
        loadManager(project, projectDir)
    }


    private fun loadManager(project: Project, projectDir: File) {
        try {
            createInstance(project, projectDir)
        } catch (e: Exception) {
            // oops, use embedded jars directly
            activeClassLoader = getOriginClassLoader()
            val juggManagerCreator = JuggManagerCreator(project, projectDir, "embedded_directly")
            this.juggManagerCreator = juggManagerCreator
            juggManager = juggManagerCreator.create()
            juggManagerCreator.printCreateError(e)
        }
    }

    private fun createInstance(project: Project, projectDir: File) {
        val jarFileNames = JuggHotUpdateBootstrap.activeJarFileNames
        val classLoader = resolveActiveClassLoader(jarFileNames, JuggHotUpdateBootstrap.storageDir)
        val creatorName = if (jarFileNames.isNotEmpty()) "hot_update" else "embedded"

        val juggCreatorObj = classLoader
            .loadClass(JuggManagerCreator::class.java.name)
            .getConstructor(Project::class.java, File::class.java, String::class.java)
            .newInstance(project, projectDir, creatorName)
        val juggManagerObj = juggCreatorObj::class.java.getMethod("create").invoke(juggCreatorObj)

        // use delegate invoke cross classloader
        juggManagerCreator = Proxy.newProxyInstance(
            IJuggManagerCreator::class.java.classLoader,
            arrayOf<Class<*>>(IJuggManagerCreator::class.java)
        ) { _, method, args ->
            juggCreatorObj::class.java.getMethod(method.name, *method.parameterTypes)
                .invoke(juggCreatorObj, *(args ?: emptyArray()))
        } as IJuggManagerCreator

        juggManager = Proxy.newProxyInstance(
            IJuggManagerCaller::class.java.classLoader,
            arrayOf<Class<*>>(IJuggManagerCaller::class.java)
        ) { _, method, args ->
            juggManagerObj::class.java.getMethod(method.name, *method.parameterTypes)
                .invoke(juggManagerObj, *(args ?: emptyArray()))
        } as IJuggManagerCaller
    }

    internal fun resolveActiveClassLoader(jarFileNames: Array<String>, storageDir: File): ClassLoader {
        val classLoader = if (jarFileNames.isNotEmpty()) {
            getHotUpdateClassLoader(jarFileNames, storageDir)
        } else {
            getOriginClassLoader()
        }
        activeClassLoader = classLoader
        return classLoader
    }

    private fun getHotUpdateClassLoader(jarFileNames: Array<String>, storageDir: File): ClassLoader {
        val currentCacheKey = getCacheKey(jarFileNames, storageDir)
        if (cacheHotUpdateClassLoader != null) {
            if (cacheKey == currentCacheKey) {
                return cacheHotUpdateClassLoader!!
            }
        }

        cacheHotUpdateClassLoader = createHotUpdateClassLoader(jarFileNames, storageDir)
        cacheKey = currentCacheKey
        return cacheHotUpdateClassLoader!!
    }

    private fun createHotUpdateClassLoader(jarFileNames: Array<String>, storageDir: File): ClassLoader {
        val jarFiles = jarFileNames.map { jarFileName ->
            val jarFile = storageDir.resolve(jarFileName)
            if (!jarFile.exists()) {
                throw IllegalStateException("Jugg hot update jar file not found: $jarFile")
            }
            jarFile.setLastModified(System.currentTimeMillis())
            return@map jarFile
        }

        return JuggPriorityURLClassLoader(
            jarFiles.map { it.toURI().toURL() }.toTypedArray(),
            getOriginClassLoader(),
            ::shouldUseOriginClassLoader,
        )
    }

    private fun getOriginClassLoader(): ClassLoader {
        return JuggLoader::class.java.classLoader
    }

    fun release() {
        juggManagerCreator?.release()
    }

    companion object {
        val canNotHotUpdatePackage = setOf(
            "com.sickworm.intellij.jugg.loader",
            "com.sickworm.intellij.jugg.ide",
            "com.intellij",
        )

        private val hostBridgeRoots = listOf(
            PlatformApi::class.java,
            IPlatformApi::class.java,
            IdeaPlatformApi::class.java,
            IJuggManagerCaller::class.java,
            IJuggManagerCreator::class.java,
            AndroidTestRunSpec::class.java,
            JuggGlobalPathManager::class.java,
            JuggProcessLease::class.java,
        )

        // Pin the host bridge roots and their full transitive Jugg/Kotlin signature closure to one classloader.
        private val hostPlatformBridgeClassNames = collectHostBridgeClassNames(hostBridgeRoots)

        val canNotHotUpdateClass = setOf(
            // com.intellij.ui.components.DropDownLink.<init>(java.lang.Object, java.util.List, java.util.function.Consumer, int, kotlin.jvm.internal.DefaultConstructorMarker)
            // com.intellij.ui.components.DropDownLink.<init>(java.lang.Object, kotlin.jvm.functions.Function1)
            "kotlin.jvm.internal.DefaultConstructorMarker",
            "kotlin.jvm.functions.Function1",
        ) + hostPlatformBridgeClassNames

        private var cacheKey: String? = null
        private var cacheHotUpdateClassLoader: ClassLoader? = null
        @Volatile
        private var activeClassLoader: ClassLoader? = null

        @JvmStatic
        fun getClassLoader(): ClassLoader {
            return activeClassLoader ?: JuggLoader::class.java.classLoader
        }

        internal fun shouldUseOriginClassLoader(className: String): Boolean {
            // Use the origin classloader for host packages except JuggManagerCreator, which bootstraps hot-update code.
            if (className == JuggManagerCreator::class.java.name) {
                return false
            }
            if (canNotHotUpdateClass.any { className == it || className.startsWith("$it\$") }) {
                return true
            }
            val packageName = className.substringBeforeLast('.', "")
            return canNotHotUpdatePackage.contains(packageName)
        }

        private fun getCacheKey(jarFileNames: Array<String>, storageDir: File): String {
            return "${JuggHotUpdateBootstrap.currentEmbeddedBuildTime}:${storageDir.absolutePath}:${jarFileNames.joinToString(",")}"
        }

        private fun collectHostBridgeClassNames(roots: List<Class<*>>): Set<String> {
            val visited = linkedSetOf<Class<*>>()
            val visitedTypes = hashSetOf<Type>()
            val queue = ArrayDeque<Class<*>>()

            fun enqueueClass(rawType: Class<*>) {
                var componentType = rawType
                while (componentType.isArray) {
                    componentType = componentType.componentType
                }
                if (componentType.isPrimitive || componentType == Void.TYPE) {
                    return
                }
                if (!isBridgeManagedClass(componentType.name)) {
                    return
                }
                if (visited.add(componentType)) {
                    queue.add(componentType)
                }
            }

            fun enqueueType(type: Type?) {
                if (type == null || !visitedTypes.add(type)) {
                    return
                }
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
                    .filter { isCrossLoaderAccessible(it.modifiers) }
                    .forEach(::enqueueClass)
                current.declaredFields
                    .filter { isCrossLoaderAccessible(it.modifiers) && !it.isSynthetic }
                    .forEach { enqueueType(it.genericType) }
                current.declaredConstructors
                    .filter { isCrossLoaderAccessible(it.modifiers) }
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
                    .filter { isCrossLoaderAccessible(it.modifiers) }
                    .forEach { method ->
                        enqueueType(method.genericReturnType)
                        method.genericParameterTypes.forEach(::enqueueType)
                        method.genericExceptionTypes.forEach(::enqueueType)
                    }
            }

            return visited
                .map(Class<*>::getName)
                .filterNot { className -> canNotHotUpdatePackage.contains(className.substringBeforeLast('.', "")) }
                .toSet()
        }

        private fun isCrossLoaderAccessible(modifiers: Int): Boolean {
            return Modifier.isPublic(modifiers) || Modifier.isProtected(modifiers)
        }

        private fun isBridgeManagedClass(className: String): Boolean {
            return className.startsWith(JUGG_PACKAGE_PREFIX) || className.startsWith(KOTLIN_PACKAGE_PREFIX)
        }

        private const val JUGG_PACKAGE_PREFIX = "com.sickworm.intellij.jugg."
        private const val KOTLIN_PACKAGE_PREFIX = "kotlin."
    }
}
