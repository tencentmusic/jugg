package com.sickworm.intellij.jugg.project.change

import com.intellij.openapi.diagnostic.Logger
import com.sickworm.intellij.jugg.compiler.CompileFile
import com.sickworm.intellij.jugg.compiler.ICompileContext
import com.sickworm.intellij.jugg.compiler.external.isInExternalBuildCacheDirectory
import com.sickworm.intellij.jugg.compiler.external.resolveDeletedPrerequisiteTrigger
import com.sickworm.intellij.jugg.compiler.external.resolveExternalBuilds
import com.sickworm.intellij.jugg.project.info.ModuleInfo
import com.sickworm.intellij.jugg.compiler.relativePathForPrintSafe
import com.sickworm.intellij.jugg.git.FileMatcher
import com.sickworm.intellij.jugg.git.IFileMatcher
import com.sickworm.intellij.jugg.gradle.compile.isChild
import com.sickworm.intellij.jugg.gradle.compile.pathEquals
import com.sickworm.intellij.jugg.ide.bean.JuggSettings
import com.sickworm.intellij.jugg.project.runtime.JuggPathManager
import java.io.File
import java.nio.file.Path

/**
 * Filter file changes that is related to source file of this [projectDir]
 */
class FileChangesHandler(
    private val projectDir: File,
    private val juggRootDir: File,
    private val logger: Logger,
) :
    IFileChangesHandler
{

    companion object {
        internal val DEFAULT_BUILD_FILE_RULES: List<String> = listOf(
            "*.gradle",
            "*.gradle.kts",
            "*.jar",
            "*.aar",
            "*.aidl",
            "local.properties",
            "gradle.properties",
            "libs.versions.toml",
        )
    }

    private var buildFileMatcher: IFileMatcher = FileMatcher().also {
        it.init(projectDir, DEFAULT_BUILD_FILE_RULES)
    }

    private var customBuildFileRules = emptyList<String>()
    private var doNotIgnoreModulePaths = emptyList<String>()

    fun getCustomBuildFileRules(): List<String> = customBuildFileRules
    fun getDoNotIgnoreModulePaths(): List<String> = doNotIgnoreModulePaths


    @Volatile
    private var scope = Scope(
        allModules = emptyList(),
        compiledModules = emptyList(),
        compiledModuleRoots = emptyList(),
        buildDirs = emptyList(),
        scanRoots = listOf(projectDir.normalizedPath),
        excludedExternalBuildDirs = emptyList(),
    )
    @Volatile
    private var listenedContext: ICompileContext? = null

    @Suppress("ConvertArgumentToSet")
    override fun init(compileContext: ICompileContext) {
        if (listenedContext !== compileContext) {
            listenedContext = compileContext
            compileContext.listenUpdate {
                if (listenedContext === compileContext) {
                    updateScope(compileContext)
                }
            }
        }
        updateScope(compileContext)
    }

    internal fun initWithModules(
        modules: Map<String, ModuleInfo>,
        applicationModule: ModuleInfo? = null,
    ) {
        updateScope(modules, applicationModule)
    }

    private fun updateScope(compileContext: ICompileContext) {
        updateScope(compileContext.modules, compileContext.applicationModule)
    }

    private fun updateScope(
        modules: Map<String, ModuleInfo>,
        applicationModule: ModuleInfo?,
    ) {
        logger.debug("init FileChangesHandler")
        val allModules = modules.values.toList()
        val buildDirs = allModules.flatMap { module ->
            // buildPathInfo roots may point to fetched classpath storage after a remote build.
            val localBuildDir = module.buildPathInfo.copy(
                projectRootDir = module.projectRootDir,
                moduleRootDir = module.moduleRootDir,
            ).buildDir
            listOf(localBuildDir, File(module.moduleRootDir, "build"))
        }.map {
            it.absoluteFile.normalize()
        }.distinctBy {
            it.path
        }

        var ignoreModules = emptyList<ModuleInfo>()
        if (JuggSettings.isIgnoreWontCompileModules) {
            val notCompiledModuleNames = findNotCompiledWithApplicationModules(modules, applicationModule)
            ignoreModules = allModules.filter { module ->
                if (doNotIgnoreModulePaths.contains(module.moduleStdPath)) {
                    return@filter false
                }
                if (notCompiledModuleNames.contains(module.name)) {
                    return@filter true
                }
                return@filter false
            }
        }

        val compiledModules = allModules - ignoreModules
        scope = createScope(allModules, compiledModules, buildDirs)
        val sourceDirs = compiledModules.flatMap { it.sourceDirs }
        val resourceDirs = compiledModules.flatMap { it.resourceDirs }
        val assetDirs = compiledModules.flatMap { it.assetsDirs }
        logger.debug("""
            |File changes scope:
            |    source dirs:
            |        ${sourceDirs.relativePathForPrintSafe(projectDir) }
            |    resource dirs:
            |        ${resourceDirs.relativePathForPrintSafe(projectDir) }
            |    asset dirs:
            |        ${assetDirs.relativePathForPrintSafe(projectDir) }
            |    ignore modules(won't compile):
            |        ${ignoreModules.joinToString(", ") { "${it.moduleStdPath}(${it.name})" }}
            |""".trimMargin())
    }

    private fun findNotCompiledWithApplicationModules(
        modules: Map<String, ModuleInfo>,
        applicationModule: ModuleInfo?,
    ): Set<String> {
        val notCompiledModuleNames = modules.keys.toMutableSet()
        if (applicationModule == null) {
            logger.debug("findNotCompiledWithApplicationModules applicationModule is null, exit finding")
            return emptySet()
        }

        notCompiledModuleNames.remove(applicationModule.name)
        var parentModules = listOf(applicationModule)
        var depthLimit = 100 // avoid dead loop
        while (parentModules.isNotEmpty() && depthLimit-- > 0) {
            val nextParentModules = mutableListOf<ModuleInfo>()
            parentModules.forEach parentModulesLoop@{ parentModule ->
                parentModule.moduleDependencies.forEach { moduleDependency ->
                    val hasKey = notCompiledModuleNames.remove(moduleDependency.moduleName)
                    if (!hasKey) {
                        // already checked, continue
                        return@forEach
                    }
                    val dependModuleInfo = modules[moduleDependency.moduleName]
                    if (dependModuleInfo != null) {
                        nextParentModules.add(dependModuleInfo)
                    }
                }
            }
            parentModules = nextParentModules
        }

        logger.debug("findNotCompiledWithApplicationModules result: $notCompiledModuleNames")
        return notCompiledModuleNames
    }

    override fun filter(file: List<File>): List<ChangedFile> {
        val result = mutableListOf<ChangedFile>()
        file.forEach {
            if (it.isDirectory) {
                if (!shouldExpandDirectory(it)) {
                    return@forEach
                }
                it.listFiles()?.toList()?.let { subFiles ->
                    val subResult = filter(subFiles)
                    result.addAll(subResult)
                }
            } else {
                val changeFile = toChangeFile(it)
                if (changeFile != null) {
                    result.add(changeFile)
                }
            }
        }
        return result.distinctBy { it.file.path }
    }

    override fun updateBuildFileRules(rules: List<String>, doNotIgnoreModulePaths: List<String>) {
        logger.debug("updateBuildFileRules: $rules, doNotIgnoreModulePaths: $doNotIgnoreModulePaths")
        this.customBuildFileRules = rules.toList()
        val newRules = DEFAULT_BUILD_FILE_RULES + rules
        buildFileMatcher.init(projectDir, newRules)
        this.doNotIgnoreModulePaths = doNotIgnoreModulePaths

        if (scope.allModules.isNotEmpty()) {
            appendCompiledModules()
        }
    }

    private fun appendCompiledModules() {
        val currentScope = scope
        var compiledModules = currentScope.compiledModules
        doNotIgnoreModulePaths.forEach { doNotIgnoreModulePath ->
            val isNotInCompiledModules = compiledModules.all {
                it.moduleStdPath != doNotIgnoreModulePath
            }
            if (isNotInCompiledModules) {
                val relativeModule = currentScope.allModules.find {
                    it.moduleStdPath == doNotIgnoreModulePath
                }
                if (relativeModule == null) {
                    logger.debug("doNotIgnoreModulePath not found for $doNotIgnoreModulePath")
                } else {
                    compiledModules = compiledModules + relativeModule
                    logger.debug("doNotIgnoreModulePath add $doNotIgnoreModulePath, " +
                            "srcDirs: ${relativeModule.sourceDirs}, " +
                            "resourceDirs: ${relativeModule.resourceDirs}, " +
                            "assetDirs: ${relativeModule.assetsDirs}")
                }
            }
        }
        scope = createScope(currentScope.allModules, compiledModules, currentScope.buildDirs)
    }

    private fun createScope(
        allModules: List<ModuleInfo>,
        compiledModules: List<ModuleInfo>,
        buildDirs: List<File>,
    ): Scope {
        val externalSourceDirs = compiledModules.flatMap { module ->
            module.externalBuildInfos.flatMap { it.inputDirs }.map { it.directory }
        }
        val scanRoots = (listOf(projectDir) + compiledModules.map { it.moduleRootDir } + externalSourceDirs)
            .map { it.normalizedPath }
            .distinct()
        val excludedExternalBuildDirs = compiledModules.flatMap { module ->
            module.externalBuildInfos.flatMap { it.excludedDirs }
        }.map { it.normalizedPath }.distinct()
        val compiledModuleRoots = compiledModules.map { module ->
            CompiledModuleRoots(
                module = module,
                sourceDirs = module.sourceDirs.map { NormalizedRoot(it, it.normalizedPath) },
                resourceDirs = module.resourceDirs.map { NormalizedRoot(it, it.normalizedPath) },
                assetsDirs = module.assetsDirs.map { NormalizedRoot(it, it.normalizedPath) },
            )
        }
        return Scope(allModules, compiledModules, compiledModuleRoots, buildDirs, scanRoots, excludedExternalBuildDirs)
    }

    private fun shouldExpandDirectory(directory: File): Boolean {
        if (directory.isInBuildDir || directory.hasExcludedExternalBuildDirectory()) {
            return false
        }
        val directoryPath = directory.normalizedPath
        return scope.scanRoots.any { scanRoot ->
            directoryPath.startsWith(scanRoot) || scanRoot.startsWith(directoryPath)
        }
    }

    private fun toChangeFile(file: File): ChangedFile? {
        // is directory
        if (file.isDirectory) {
            return null
        }
        if (file.isInBuildDir) {
            return null
        }
        // A removed path has no input type to restore: external build inputs describe current
        // sources, and removing one from the APK needs a full Run instead of an incremental build.
        // Deleted codegen trigger files are the exception: they still produce ExternalBuildSource
        // so the compile precheck can fall back to a full Gradle build.
        if (!file.exists()) {
            return checkDeletedPrerequisiteTrigger(file)
        }

        checkBuildFiles(file)?.let {
            return it
        }
        checkAndroidManifest(file)?.let {
            return it
        }
        checkComposeResource(file)?.let {
            return it
        }
        checkSource(file)?.let {
            return it
        }
        // check after source to exclude files in resource and assets
        checkNativeLib(file)?.let {
            return it
        }
        checkExternalBuildSource(file)?.let {
            return it
        }

        return null
    }

    private fun checkExternalBuildSource(file: File): ChangedFile? {
        if (file.hasExcludedExternalBuildDirectory()) {
            return null
        }
        val target = resolveExternalBuilds(getModules(), file).firstOrNull() ?: return null
        val baseDir = target.matchedInputDir?.directory
            ?: file.absoluteFile.normalize().parentFile
            ?: return null
        return ChangedFile(CompileFile.Type.ExternalBuildSource, file, baseDir, target.module)
    }

    private fun checkDeletedPrerequisiteTrigger(file: File): ChangedFile? {
        if (file.hasExcludedExternalBuildDirectory()) {
            return null
        }
        val target = resolveDeletedPrerequisiteTrigger(getModules(), file) ?: return null
        val baseDir = target.matchedInputDir?.directory
            ?: file.absoluteFile.normalize().parentFile
            ?: return null
        return ChangedFile(CompileFile.Type.ExternalBuildSource, file, baseDir, target.module)
    }

    private fun checkComposeResource(file: File): ChangedFile? {
        if (file.name == ".DS_Store") {
            return null
        }
        val normalizedFile = file.normalize()
        getModules().forEach { module ->
            val resourceDir = module.composeResourceInfo
                ?.resourceDirectories
                ?.firstOrNull {
                    normalizedFile.path.startsWith(it.directory.normalize().path + File.separator)
                }
                ?: return@forEach
            return ChangedFile(CompileFile.Type.ComposeResource, file, resourceDir.directory, module)
        }
        return null
    }

    private fun checkSource(file: File): ChangedFile? {
        val moduleRoots = scope.compiledModuleRoots
        if (moduleRoots.isEmpty()) {
            logger.warn("getModules compiledModules not set to FileChangesManager, this should not happened")
            return null
        }

        val sourcePath = file.normalizedPath
        var bestMatch: SourceRootMatch? = null
        var matchedSourceDirWithUnsupportedExtension = false

        // Prefer the deepest declared root so nested res/assets directories inside sourceDirs are
        // classified properly; on equal-depth shared roots, keep .java/.kt as source files.
        moduleRoots.forEach { roots ->
            val module = roots.module
            roots.sourceDirs.forEach { root ->
                if (sourcePath.startsWith(root.path)) {
                    val type = when (file.extension) {
                        "java" -> CompileFile.Type.Java
                        "kt" -> CompileFile.Type.Kotlin
                        else -> {
                            matchedSourceDirWithUnsupportedExtension = true
                            null
                        }
                    }
                    if (type != null) {
                        bestMatch = selectMoreSpecificMatch(
                            bestMatch,
                            SourceRootMatch(type, root.dir, module, depth = root.path.nameCount, priority = 3),
                        )
                    }
                }
            }

            roots.resourceDirs.forEach { root ->
                if (sourcePath.startsWith(root.path)) {
                    bestMatch = selectMoreSpecificMatch(
                        bestMatch,
                        SourceRootMatch(CompileFile.Type.Resource, root.dir, module, depth = root.path.nameCount, priority = 2),
                    )
                }
            }

            roots.assetsDirs.forEach { root ->
                if (sourcePath.startsWith(root.path)) {
                    bestMatch = selectMoreSpecificMatch(
                        bestMatch,
                        SourceRootMatch(CompileFile.Type.Asset, root.dir, module, depth = root.path.nameCount, priority = 1),
                    )
                }
            }
        }

        val match = bestMatch
        if (match == null) {
            if (matchedSourceDirWithUnsupportedExtension) {
                logger.debug("source file ${file.name} has invalid extension, ignore")
            }
            return null
        }
        if (match.type == CompileFile.Type.Resource && file.name == ".DS_Store") {
            logger.debug("resource file ${file.name} has invalid extension, ignore")
            return null
        }
        return ChangedFile(match.type, file, match.baseDir, match.module)
    }

    private fun selectMoreSpecificMatch(
        current: SourceRootMatch?,
        candidate: SourceRootMatch,
    ): SourceRootMatch {
        if (current == null) {
            return candidate
        }
        return when {
            candidate.depth > current.depth -> candidate
            candidate.depth < current.depth -> current
            candidate.priority > current.priority -> candidate
            else -> current
        }
    }

    private fun checkBuildFiles(file: File): ChangedFile? {
        val isInJuggDir = file.isChild(juggRootDir)
        if (isInJuggDir) {
            return null
        }

        val gradleJuggDir = JuggPathManager(projectDir).stableGradleDir
        if (file.isChild(gradleJuggDir)) {
            return null
        }

        val isMatched = buildFileMatcher.isMatch(file)
        if (!isMatched) {
            return null
        }

        getModules().forEach inner@{ module ->
            val moduleRootDir = module.moduleRootDir
            if (file.isChild(moduleRootDir)) {
                return ChangedFile(
                    CompileFile.Type.BuildFile,
                    file,
                    moduleRootDir,
                    module
                )
            }
        }

        val projectRootDir = getProjectRootDir()
        if (projectRootDir != null && file.isChild(projectRootDir)) {
            return ChangedFile(
                CompileFile.Type.BuildFile,
                file,
                projectRootDir,
                ModuleInfo.virtualModule
            )
        }

        return null
    }

    private fun checkAndroidManifest(file: File): ChangedFile? {
        val isAndroidManifest = file.name == "AndroidManifest.xml"
        if (!isAndroidManifest) {
            return null
        }
        val isInJuggDir = file.isChild(juggRootDir)
        if (isInJuggDir) {
            return null
        }

        getModules().forEach inner@{ module ->
            val moduleRootDir = module.moduleRootDir
            if (file.isChild(moduleRootDir)) {
                return ChangedFile(
                    CompileFile.Type.AndroidManifest,
                    file,
                    moduleRootDir,
                    module
                )
            }
        }

        return null
    }

    private val File.isInBuildDir: Boolean get() {
        val file = absoluteFile.normalize()
        return scope.buildDirs.any { buildDir ->
            file.pathEquals(buildDir) || file.isChild(buildDir)
        }
    }

    private val abiFolders = listOf("armeabi", "armeabi-v7a", "arm64-v8a", "x86", "x86_64")

    private fun File.hasExcludedExternalBuildDirectory(): Boolean {
        if (isInExternalBuildCacheDirectory()) {
            return true
        }
        val path = normalizedPath
        return scope.excludedExternalBuildDirs.any { path.startsWith(it) }
    }

    private fun checkNativeLib(file: File): ChangedFile? {
        // simply check the extension and parent file
        val isNativeLib = file.extension == "so"
        if (!isNativeLib) {
            return null
        }
        val isAbiFolder = file.parentFile.name in abiFolders
        if (!isAbiFolder) {
            return null
        }

        val isInJuggDir = file.isChild(juggRootDir)
        if (isInJuggDir) {
            return null
        }

        getModules().forEach inner@{ module ->
            val moduleRootDir = module.moduleRootDir
            if (file.isChild(moduleRootDir)) {
                return ChangedFile(CompileFile.Type.NativeLib, file, file.parentFile.parentFile, ModuleInfo.virtualModule)
            }
        }

        val projectRootDir = getProjectRootDir()
        if (projectRootDir != null && file.isChild(projectRootDir)) {
            return ChangedFile(CompileFile.Type.NativeLib, file, file.parentFile.parentFile, ModuleInfo.virtualModule)
        }
        return null
    }

    private fun getProjectRootDir(): File? {
        return getModules().firstOrNull()?.projectRootDir
    }

    private fun getModules(): Collection<ModuleInfo> {
        val modules = scope.compiledModules
        if (modules.isEmpty()) {
            logger.warn("getModules compiledModules not set to FileChangesManager, this should not happened")
            return emptyList()
        }

        return modules
    }

    private val File.normalizedPath: Path
        get() = toPath().toAbsolutePath().normalize()

    private data class NormalizedRoot(
        val dir: File,
        val path: Path,
    )

    private data class CompiledModuleRoots(
        val module: ModuleInfo,
        val sourceDirs: List<NormalizedRoot>,
        val resourceDirs: List<NormalizedRoot>,
        val assetsDirs: List<NormalizedRoot>,
    )

    private data class SourceRootMatch(
        val type: CompileFile.Type,
        val baseDir: File,
        val module: ModuleInfo,
        val depth: Int,
        val priority: Int,
    )

    private data class Scope(
        val allModules: List<ModuleInfo>,
        val compiledModules: List<ModuleInfo>,
        val compiledModuleRoots: List<CompiledModuleRoots>,
        val buildDirs: List<File>,
        val scanRoots: List<Path>,
        val excludedExternalBuildDirs: List<Path>,
    )
}
