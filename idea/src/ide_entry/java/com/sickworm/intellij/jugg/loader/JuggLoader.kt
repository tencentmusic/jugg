package com.sickworm.intellij.jugg.loader

import com.intellij.openapi.project.Project
import com.sickworm.intellij.jugg.ide.*
import com.sickworm.intellij.jugg.ide.logic.IdeaPlatformApi
import com.sickworm.intellij.jugg.platform.IPlatformApi
import com.sickworm.intellij.jugg.platform.PlatformApi
import java.io.File
import java.lang.reflect.Proxy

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
        ) isUseOriginClassLoader@{ className ->
            // using origin class loader to load classes in canNotHotUpdatePackage except JuggManagerCreator
            // package in loader and ide is unable to hot update because these classes will initialized by Idea.
            if (className == JuggManagerCreator::class.java.name) {
                return@isUseOriginClassLoader false
            }
            if (canNotHotUpdateClass.any { className.startsWith(it) }) {
                return@isUseOriginClassLoader true
            }
            val packageName = className.substring(0, className.lastIndexOf('.'))
            return@isUseOriginClassLoader canNotHotUpdatePackage.contains(packageName)
        }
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

        // The host implementation and every direct Jugg type in its interface descriptor must use one classloader.
        private val hostPlatformBridgeClassNames = buildSet {
            add(PlatformApi::class.java.name)
            add(IPlatformApi::class.java.name)
            add(IdeaPlatformApi::class.java.name)
            IPlatformApi::class.java.methods.forEach { method ->
                addHostPlatformBridgeClass(this, method.returnType)
                method.parameterTypes.forEach { addHostPlatformBridgeClass(this, it) }
            }
        }

        val canNotHotUpdateClass = setOf(
            "com.sickworm.intellij.jugg.project.runtime.JuggGlobalPathManager",
            "com.sickworm.intellij.jugg.project.runtime.JuggProcessLease",
            // com.intellij.ui.components.DropDownLink.<init>(java.lang.Object, java.util.List, java.util.function.Consumer, int, kotlin.jvm.internal.DefaultConstructorMarker)
            // com.intellij.ui.components.DropDownLink.<init>(java.lang.Object, kotlin.jvm.functions.Function1)
            "kotlin.jvm.internal.DefaultConstructorMarker",
            "kotlin.jvm.functions.Function1",
            "com.sickworm.intellij.jugg.deploy.instrument.AndroidTestRunSpec",
        ) + hostPlatformBridgeClassNames

        private var cacheKey: String? = null
        private var cacheHotUpdateClassLoader: ClassLoader? = null
        @Volatile
        private var activeClassLoader: ClassLoader? = null

        @JvmStatic
        fun getClassLoader(): ClassLoader {
            return activeClassLoader ?: JuggLoader::class.java.classLoader
        }

        private fun getCacheKey(jarFileNames: Array<String>, storageDir: File): String {
            return "${JuggHotUpdateBootstrap.currentEmbeddedBuildTime}:${storageDir.absolutePath}:${jarFileNames.joinToString(",")}"
        }

        private fun addHostPlatformBridgeClass(classNames: MutableSet<String>, type: Class<*>) {
            var componentType = type
            while (componentType.isArray) {
                componentType = componentType.componentType
            }
            if (!componentType.isPrimitive && componentType.name.startsWith(JUGG_PACKAGE_PREFIX)) {
                classNames.add(componentType.name)
            }
        }

        private const val JUGG_PACKAGE_PREFIX = "com.sickworm.intellij.jugg."
    }
}
