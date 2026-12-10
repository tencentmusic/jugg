package com.sickworm.intellij.jugg.deploy

import com.intellij.openapi.diagnostic.Logger
import com.sickworm.intellij.jugg.compiler.CompileFile
import com.sickworm.intellij.jugg.compiler.CompileOutput
import com.sickworm.intellij.jugg.compiler.ClassPreparation
import com.sickworm.intellij.jugg.compiler.DesugarInfo
import com.sickworm.intellij.jugg.compiler.obfuscation.ClassObfuscator
import com.sickworm.intellij.jugg.compiler.obfuscation.MinifyInfo
import com.sickworm.intellij.jugg.compiler.source.kotlin.KmModuleMergerForCompilation
import com.sickworm.intellij.jugg.deploy.data.ClassAnalysis
import com.sickworm.intellij.jugg.deploy.data.ClassAnalysisBatch
import com.sickworm.intellij.jugg.deploy.data.ClassFileParser
import com.sickworm.intellij.jugg.deploy.data.ClassSourceReader
import com.sickworm.intellij.jugg.deploy.data.DeployDataGenerator
import com.sickworm.intellij.jugg.deploy.data.EffectedClassNode
import com.sickworm.intellij.jugg.deploy.data.SourceFileManager
import com.sickworm.intellij.jugg.deploy.data.sources
import com.sickworm.intellij.jugg.deploy.run.JuggDeployData
import com.sickworm.intellij.jugg.logger.TimeLogger
import com.sickworm.intellij.jugg.project.change.ChangedFile
import com.sickworm.intellij.jugg.project.info.ModuleInfo
import com.sickworm.intellij.jugg.project.runtime.JuggPathManager
import java.io.File

/**
 * Computes compile-time effected scope for incremental deploy.
 */
class CompileEffectAnalyzer(
    private val pathManager: JuggPathManager,
    private val deployDataGenerator: DeployDataGenerator,
    private val sourceFileManager: SourceFileManager,
    private val logger: Logger,
) {
    /** Removes extracted dependency classes when deploy files are initialized. */
    fun clear() {
        val dir = pathManager.extractedClassesDir
        try {
            if (dir.exists() && !dir.deleteRecursively()) {
                logger.debug("Delete extracted dependency classes failed: $dir")
            }
        } catch (e: Exception) {
            logger.debug("Delete extracted dependency classes failed: $dir", e)
        }
    }

    /**
     * Computes next-round recompile file set from staged dex and compiled source deltas.
     */
    fun getRecompileFiles(
        stagingFiles: List<CompileOutput>,
        compiledFiles: List<ChangedFile>,
        moduleInfos: Map<String, ModuleInfo>,
        isMinified: Boolean,
        isCompilingEffectedSourceFiles: Boolean,
        classObfuscator: ClassObfuscator?,
        activeRootModules: List<ModuleInfo> = emptyList(),
    ): RecompileFiles {
        val deployItems = stagingFiles
            .filter { it.type == CompileOutput.Type.Dex }
            .map { it.toDeployItem() }
        val changedSourcePaths = compiledFiles
            .filter { it.type == CompileFile.Type.Java || it.type == CompileFile.Type.Kotlin }
            .map { it.file.stdAbsPath }
            .distinct()
        val constRefChangedSourcePaths = if (isCompilingEffectedSourceFiles) {
            emptyList()
        } else {
            changedSourcePaths
        }

        val juggDeployData = deployDataGenerator.buildDeployData(
            deployItems,
            isNeedCheckRecompile = true,
            isNeedCheckRecompileMinifyRemovedClass = isMinified,
            isCompilingEffectedSourceFiles = isCompilingEffectedSourceFiles,
            constRefChangedSourcePaths = constRefChangedSourcePaths,
        )

        val obfuscatedClasses = juggDeployData.effectedClassNodes.map {
            val originClassName = classObfuscator?.getOriginClassSigName(it.className) ?: it.className
            it.copy(className = originClassName)
        }
        if (obfuscatedClasses.isNotEmpty()) {
            logger.debug(
                "getRecompileFiles: effectedClassesNodeForClass: ${obfuscatedClasses.map { it.className }}, " +
                    "obfuscatedClasses: ${obfuscatedClasses.map { it.className }}",
            )
        }

        if (juggDeployData.constRefEffectedSourcePaths.isNotEmpty()) {
            logger.debug("getRecompileFiles: constRef effected files=${juggDeployData.constRefEffectedSourcePaths}")
        }
        val constRefEffectedSourceFiles = juggDeployData.constRefEffectedSourcePaths.mapNotNull {
            File(it).takeIf(File::exists)
        }.distinctBy { it.stdAbsPath }

        val startTime = System.currentTimeMillis()
        // Classes already present in this compile payload do not need source recompilation.
        val compiledClassNames = (
            juggDeployData.newClasses +
                juggDeployData.hotFixModifiedClasses +
                juggDeployData.hotReloadModifiedClasses
            )
            .flatMap { it.classNodes }
            .map { classNode ->
                classObfuscator?.getOriginClassSigName(classNode.className) ?: classNode.className
            }
            .toSet()
        val effectedSourceFiles = getEffectedSourceFiles(
            effectClassNodes = obfuscatedClasses.sources,
            moduleInfos = moduleInfos,
            compiledClassNames = compiledClassNames,
            stagingFiles = stagingFiles,
            compiledFiles = compiledFiles,
            activeRootModules = activeRootModules,
            classObfuscator = classObfuscator,
        )
        val topLevelFacadeEffectedSourcePaths = getTopLevelFacadeEffectedSourcePaths(
            compiledFiles = compiledFiles,
            effectedClassNodes = obfuscatedClasses,
        )
        val recompileFiles = RecompileFiles(
            (effectedSourceFiles + constRefEffectedSourceFiles).distinctBy { it.stdAbsPath },
            emptyList(),
            juggDeployData,
            topLevelFacadeEffectedSourcePaths,
        )
        val costTime = System.currentTimeMillis() - startTime
        logger.debug("find recompile files cost: $costTime ms")
        logger.trace("[PERF] CompileEffectAnalyzer.getRecompileFiles total end, thread=${Thread.currentThread().name}")
        return recompileFiles
    }

    fun getDesugarInfo(
        preparation: ClassPreparation,
        moduleInfo: ModuleInfo,
        moduleInfos: Map<String, ModuleInfo>,
        toDir: File,
        apkFile: File,
    ): DesugarInfo {
        TimeLogger.start("getDesugarInfo")
        val stagingDefaultInterfaces = findStagingDefaultInterfaces()
        val desugarInfo = deployDataGenerator.getDesugarInfo(preparation.analysis, apkFile, stagingDefaultInterfaces)
        val defaultInterfaces = desugarInfo.allInterfacesWithDefaultMethod
        logger.debug("getAllDesugarClasspath all defaultInterfaces: $defaultInterfaces")
        val interfaceFiles = getClassFilesByName(defaultInterfaces, moduleInfo, moduleInfos)
        val superclassFiles = if (defaultInterfaces.isEmpty()) {
            emptyList()
        } else {
            getDesugarSuperclassFiles(preparation.analysis, moduleInfo, moduleInfos)
        }
        val files = (interfaceFiles + superclassFiles + preparation.requiredClasspathFiles.map {
            ChangedFile(it.type, it.file, it.baseDir, it.module, it.extraInfo)
        }).distinctBy {
            it.file.relativeTo(it.baseDir).path
        }
        logger.debug("getAllDesugarClasspath all files: ${files.map { it.file.path }}")
        files.forEach {
            val relativePath = it.file.relativeTo(it.baseDir).path
            val destFile = File(toDir, relativePath)
            it.file.copyTo(destFile, overwrite = true)
        }
        TimeLogger.end("getDesugarInfo", logger)
        return desugarInfo
    }

    /**
     * Collects interfaces that already produced desugared companion dex files in current staging
     * before this compile round is committed to deploy history.
     */
    private fun findStagingDefaultInterfaces(): Set<String> {
        val stagingClassesDir = File(pathManager.stagingDir, "classes")
        if (!stagingClassesDir.isDirectory) {
            return emptySet()
        }
        return stagingClassesDir.walkTopDown()
            .filter { it.isFile && it.extension == "dex" }
            .mapNotNull { file ->
                val relativePath = file.relativeTo(stagingClassesDir).path.replace('\\', '/')
                val descriptor = "L${relativePath.removeSuffix(".dex")};"
                when {
                    descriptor.endsWith(desugarDefaultInterfaceSuffix) ->
                        descriptor.interfaceNameFromDesugaredDefaultMethodClass
                    descriptor.endsWith(desugarDefaultInterfaceSuffix2) ->
                        descriptor.interfaceNameFromDesugaredDefaultMethodClass2
                    else -> null
                }
            }
            .toSet()
    }

    /** Resolves the complete external superclass chain required by D8 method dispatch analysis. */
    private fun getDesugarSuperclassFiles(
        analysis: ClassAnalysisBatch,
        moduleInfo: ModuleInfo,
        moduleInfos: Map<String, ModuleInfo>,
    ): List<ChangedFile> {
        val pendingClasses = analysis.externalSuperClasses.toMutableSet()
        val visitedClasses = mutableSetOf<String>()
        val superclassFiles = mutableListOf<ChangedFile>()
        while (pendingClasses.isNotEmpty()) {
            val classNames = pendingClasses.filter { visitedClasses.add(it) }
            pendingClasses.clear()
            if (classNames.isEmpty()) {
                continue
            }
            val foundFiles = getClassFilesByName(classNames, moduleInfo, moduleInfos)
            superclassFiles.addAll(foundFiles)
            pendingClasses.addAll(getExternalSuperClassesFromHeaders(foundFiles.map { it.file }))
        }
        logger.debug("getAllDesugarClasspath all superClasses: ${visitedClasses.toList()}")
        return superclassFiles
    }

    private fun getExternalSuperClassesFromHeaders(classFiles: List<File>): Set<String> {
        val analyses = classFiles.map { file ->
            val header = ClassFileParser.analyzeHeader(file.readBytes())
            ClassAnalysis(
                className = header.className,
                superClass = header.superClass,
                interfaces = emptySet(),
                staticInvocationRefs = emptySet(),
                annotationDescriptors = header.annotationDescriptors,
            )
        }
        return ClassAnalysisBatch.from(analyses).externalSuperClasses
    }

    fun getMinifyInfo(
        stagingFiles: List<CompileOutput>,
        moduleInfos: Map<String, ModuleInfo>,
    ): MinifyInfo? {
        val deployItems = stagingFiles
            .filter { it.type == CompileOutput.Type.Dex }
            .map { it.toDeployItem() }

        val juggDeployData = deployDataGenerator.buildDeployData(
            deployItems,
            isNeedCheckRecompile = true,
            isNeedCheckRecompileMinifyRemovedClass = true,
            isCompilingEffectedSourceFiles = false,
        )
        val minifyEffectedNodes = juggDeployData.effectedClassNodes
            .filter { it.effectedType != EffectedClassNode.EffectedType.SOURCE }
        if (minifyEffectedNodes.isEmpty()) {
            logger.debug("getMinifyInfo: no minify effected classes")
            return null
        }

        val inlineEffectedClasses = minifyEffectedNodes.map { node ->
            com.sickworm.intellij.jugg.compiler.obfuscation.InlineEffectedClass(
                className = node.className,
                effectedByClasses = node.effectedByClasses,
            )
        }
        val classFiles = mutableMapOf<String, File>()
        val originalClassNames = minifyEffectedNodes.map { node ->
            val className = if (node.className.startsWith("L") && node.className.endsWith(";")) {
                node.className.substring(1, node.className.length - 1).replace('/', '.')
            } else {
                node.className.replace('/', '.')
            }
            className
        }

        val missingClassFiles = getMissingMinifiedClassFiles(minifyEffectedNodes, moduleInfos)
        missingClassFiles.forEach { changedFile ->
            originalClassNames.forEach { originalClassName ->
                val expectedPath = originalClassName.replace('.', '/') + ".class"
                if (changedFile.file.path.replace('\\', '/').endsWith(expectedPath)) {
                    classFiles[originalClassName] = changedFile.file
                }
            }
        }

        return MinifyInfo(
            inlineEffectedClasses = inlineEffectedClasses,
            classFiles = classFiles,
        )
    }

    private fun getEffectedSourceFiles(
        effectClassNodes: List<EffectedClassNode>,
        moduleInfos: Map<String, ModuleInfo>,
        compiledClassNames: Set<String>,
        stagingFiles: List<CompileOutput>,
        compiledFiles: List<ChangedFile>,
        activeRootModules: List<ModuleInfo>,
        classObfuscator: ClassObfuscator?,
    ): List<File> {
        val effectedSourceNodes = effectClassNodes.fillMissingSourceFile(moduleInfos)
        val effectedSourceFiles = effectedSourceNodes
            .map { it.sourceFileName }
            .distinct()
        if (effectedSourceFiles.isEmpty()) {
            return emptyList()
        }

        val allCandidateFiles = sourceFileManager.getFiles(effectedSourceFiles)
        val filesByName = allCandidateFiles.groupBy { it.name }
        val sourceRootIndex = buildSourceRootIndex(moduleInfos)
        val activeModuleNames = collectActiveModuleNames(activeRootModules, compiledFiles, moduleInfos)
        val hasGradleMergedModules = moduleInfos.values.any { it.gradleModuleName != null }
        val reverseDeps = buildReverseDependencyGraph(moduleInfos)
        val triggerModuleByClassName = buildTriggerModuleByClassName(stagingFiles, classObfuscator)
        val fallbackTriggerModules = compiledFiles
            .map { it.module.name }
            .filter { it in moduleInfos }
            .toSet()
        val upwardCache = mutableMapOf<Set<String>, Set<String>>()
        val declaredPackageCache = mutableMapOf<String, String>()

        val resolvedFiles = mutableListOf<File>()
        val missingSourceNodes = mutableListOf<EffectedClassNode>()
        val filteredOutOnlyNodes = mutableListOf<EffectedClassNode>()
        val filteredOutPaths = linkedSetOf<String>()

        effectedSourceNodes.forEach { node ->
            val rawCandidates = filesByName[node.sourceFileName].orEmpty()
            if (rawCandidates.isEmpty()) {
                missingSourceNodes.add(node)
                return@forEach
            }

            val ownedCandidates = rawCandidates.map { resolveCandidateSourceFile(it, sourceRootIndex) }
            val nodeTriggerModules = resolveNodeTriggerModules(
                effectedByClasses = node.effectedByClasses,
                triggerModuleByClassName = triggerModuleByClassName,
                moduleInfos = moduleInfos,
                classObfuscator = classObfuscator,
                fallbackTriggerModules = fallbackTriggerModules,
            )
            val upwardModules = if (nodeTriggerModules.isEmpty()) {
                emptySet()
            } else {
                upwardCache.getOrPut(nodeTriggerModules) {
                    collectUpwardModuleNames(nodeTriggerModules, reverseDeps)
                }
            }

            // Narrow by module scope before package directory so an inactive module's
            // package-matching file cannot shadow a Kotlin file in a non-standard directory.
            val moduleScoped = narrowCandidatesByModuleScope(
                candidates = ownedCandidates,
                upwardModules = upwardModules,
                activeModuleNames = activeModuleNames,
                hasGradleMergedModules = hasGradleMergedModules,
            )
            val expectedPackageDir = extractPackageDir(node.className)
            val narrowed = narrowCandidatesByPackage(
                candidates = moduleScoped,
                expectedPackageDir = expectedPackageDir,
                declaredPackageCache = declaredPackageCache,
            )

            if (narrowed.size < ownedCandidates.size) {
                val keptPaths = narrowed.map { it.file.stdAbsPath }.toSet()
                ownedCandidates.forEach { candidate ->
                    val path = candidate.file.stdAbsPath
                    if (path !in keptPaths) {
                        filteredOutPaths.add(path)
                    }
                }
            }
            if (narrowed.isEmpty()) {
                filteredOutOnlyNodes.add(node)
            } else {
                resolvedFiles.addAll(narrowed.map { it.file })
            }
        }

        if (filteredOutPaths.isNotEmpty()) {
            logger.debug("getEffectedSourceFiles: narrowed out non-matching candidates: " +
                    filteredOutPaths.toList())
        }
        if (filteredOutOnlyNodes.isNotEmpty()) {
            val filteredFiles = filteredOutOnlyNodes.map { it.sourceFileName }.distinct()
            logger.debug("getEffectedSourceFiles: all candidates filtered out by module scope: $filteredFiles")
        }
        if (missingSourceNodes.isNotEmpty()) {
            val missingFiles = missingSourceNodes.map { it.sourceFileName }.distinct()
            logger.debug("getEffectedSourceFiles: all missing source files: $missingFiles")
            val unresolvedMissingFiles = missingSourceNodes
                .filterNot { it.className in compiledClassNames }
                .map { it.sourceFileName }
                .distinct()
            if (unresolvedMissingFiles.isNotEmpty()) {
                logger.warn("getEffectedSourceFiles: missing source files: $unresolvedMissingFiles")
            } else {
                logger.debug("getEffectedSourceFiles: all missing source files are already compiled")
            }
        }
        return resolvedFiles.distinctBy { it.stdAbsPath }
    }

    private fun buildSourceRootIndex(moduleInfos: Map<String, ModuleInfo>): List<Pair<String, List<ModuleInfo>>> {
        val grouped = linkedMapOf<String, MutableList<ModuleInfo>>()
        moduleInfos.values.forEach { module ->
            module.sourceDirs.forEach { sourceDir ->
                val rootPath = normalizeFilePath(sourceDir).trimEnd('/')
                if (rootPath.isNotEmpty()) {
                    grouped.getOrPut(rootPath) { mutableListOf() }.add(module)
                }
            }
        }
        return grouped.entries
            .map { (rootPath, modules) -> rootPath to modules.distinctBy { it.name } }
            .sortedByDescending { it.first.length }
    }

    private fun resolveCandidateSourceFile(
        file: File,
        sourceRootIndex: List<Pair<String, List<ModuleInfo>>>,
    ): CandidateSourceFile {
        val normalizedFilePath = normalizeFilePath(file)
        val matched = sourceRootIndex.firstOrNull { (sourceDirPath, _) ->
            normalizedFilePath.startsWith("$sourceDirPath/")
        } ?: return CandidateSourceFile(file = file, modules = emptyList(), relativeParentDir = null)
        val relativePath = normalizedFilePath.substring(matched.first.length + 1)
        val lastSlash = relativePath.lastIndexOf('/')
        val relativeParentDir = if (lastSlash >= 0) relativePath.substring(0, lastSlash) else ""
        return CandidateSourceFile(
            file = file,
            modules = matched.second,
            relativeParentDir = relativeParentDir,
        )
    }

    private fun extractPackageDir(className: String): String? {
        if (className.isEmpty()) {
            return null
        }
        val internalName = if (className.startsWith("L") && className.endsWith(";")) {
            className.substring(1, className.length - 1)
        } else {
            className
        }.replace('.', '/')
        if (internalName.isEmpty()) {
            return null
        }
        val lastSlash = internalName.lastIndexOf('/')
        return if (lastSlash >= 0) internalName.substring(0, lastSlash) else ""
    }

    /**
     * Collects modules participating in the active build from APK roots, androidTest roots,
     * and already-compiled modules via both compile and runtime project dependencies.
     */
    private fun collectActiveModuleNames(
        activeRootModules: List<ModuleInfo>,
        compiledFiles: List<ChangedFile>,
        moduleInfos: Map<String, ModuleInfo>,
    ): Set<String> {
        if (activeRootModules.isEmpty() || moduleInfos.isEmpty()) {
            return emptySet()
        }
        val visited = mutableSetOf<String>()
        val queue = ArrayDeque<ModuleInfo>()
        fun enqueue(module: ModuleInfo) {
            val resolved = moduleInfos[module.name] ?: module
            if (visited.add(resolved.name)) {
                queue.add(resolved)
            }
        }
        activeRootModules.forEach(::enqueue)
        moduleInfos.values.filter { it.isAndroidTestModule }.forEach(::enqueue)
        compiledFiles.map { it.module }.filter { it.name in moduleInfos }.forEach(::enqueue)

        while (queue.isNotEmpty()) {
            val current = queue.removeFirst()
            val depNames = current.moduleDependencies.map { it.moduleName } +
                current.runtimeModuleDependencies.orEmpty().map { it.moduleName }
            depNames.forEach { depName ->
                val depModule = moduleInfos[depName] ?: return@forEach
                if (visited.add(depName)) {
                    queue.add(depModule)
                }
            }
        }
        return visited
    }

    private fun buildReverseDependencyGraph(moduleInfos: Map<String, ModuleInfo>): Map<String, Set<String>> {
        val dependents = mutableMapOf<String, MutableSet<String>>()
        moduleInfos.values.forEach { parent ->
            val depNames = parent.moduleDependencies.map { it.moduleName } +
                parent.runtimeModuleDependencies.orEmpty().map { it.moduleName }
            depNames.forEach { depName ->
                dependents.getOrPut(depName) { mutableSetOf() }.add(parent.name)
            }
        }
        return dependents
    }

    private fun collectUpwardModuleNames(
        triggerModuleNames: Set<String>,
        reverseDeps: Map<String, Set<String>>,
    ): Set<String> {
        val visited = mutableSetOf<String>()
        val queue = ArrayDeque<String>()
        triggerModuleNames.forEach { name ->
            if (visited.add(name)) {
                queue.add(name)
            }
        }
        while (queue.isNotEmpty()) {
            val current = queue.removeFirst()
            reverseDeps[current].orEmpty().forEach { parentName ->
                if (visited.add(parentName)) {
                    queue.add(parentName)
                }
            }
        }
        return visited
    }

    private fun buildTriggerModuleByClassName(
        stagingFiles: List<CompileOutput>,
        classObfuscator: ClassObfuscator?,
    ): Map<String, String> {
        val result = mutableMapOf<String, String>()
        stagingFiles.forEach { output ->
            if (output.type != CompileOutput.Type.Dex) {
                return@forEach
            }
            val moduleName = output.relativeModule?.name ?: return@forEach
            val relativePath = output.relativeFile.path.replace('\\', '/')
            if (!relativePath.endsWith(".dex")) {
                return@forEach
            }
            val descriptor = "L${relativePath.removeSuffix(".dex")};"
            result[descriptor] = moduleName
            classObfuscator?.getOriginClassSigName(descriptor)?.let { originDescriptor ->
                result.putIfAbsent(originDescriptor, moduleName)
            }
        }
        return result
    }

    private fun resolveNodeTriggerModules(
        effectedByClasses: List<String>,
        triggerModuleByClassName: Map<String, String>,
        moduleInfos: Map<String, ModuleInfo>,
        classObfuscator: ClassObfuscator?,
        fallbackTriggerModules: Set<String>,
    ): Set<String> {
        if (effectedByClasses.isEmpty()) {
            return fallbackTriggerModules
        }
        val matched = mutableSetOf<String>()
        var hasUnmappedTrigger = false
        effectedByClasses.forEach { triggerClass ->
            val moduleName = (triggerModuleByClassName[triggerClass]
                ?: classObfuscator?.getOriginClassSigName(triggerClass)?.let { triggerModuleByClassName[it] })
                ?.takeIf { it in moduleInfos }
            if (moduleName != null) {
                matched.add(moduleName)
            } else {
                hasUnmappedTrigger = true
            }
        }
        return if (hasUnmappedTrigger) matched + fallbackTriggerModules else matched
    }

    private fun narrowCandidatesByModuleScope(
        candidates: List<CandidateSourceFile>,
        upwardModules: Set<String>,
        activeModuleNames: Set<String>,
        hasGradleMergedModules: Boolean,
    ): List<CandidateSourceFile> {
        if (activeModuleNames.isNotEmpty()) {
            if (upwardModules.isNotEmpty()) {
                val upwardActive = candidates.filter { candidate ->
                    candidate.modules.any { it.name in upwardModules && it.name in activeModuleNames }
                }
                if (upwardActive.isNotEmpty()) {
                    return upwardActive
                }
            }
            val activeOnly = candidates.filter { candidate ->
                candidate.modules.any { it.name in activeModuleNames }
            }
            if (activeOnly.isNotEmpty()) {
                return activeOnly
            }
            if (hasGradleMergedModules) {
                if (upwardModules.isNotEmpty()) {
                    val upwardGradle = candidates.filter { candidate ->
                        candidate.modules.any { it.gradleModuleName != null && it.name in upwardModules }
                    }
                    if (upwardGradle.isNotEmpty()) {
                        return upwardGradle
                    }
                }
                return candidates.filter { candidate ->
                    candidate.modules.any { it.gradleModuleName != null }
                }
            }
        }
        if (upwardModules.isNotEmpty()) {
            val upwardOnly = candidates.filter { candidate ->
                candidate.modules.any { it.name in upwardModules }
            }
            if (upwardOnly.isNotEmpty()) {
                return upwardOnly
            }
        }
        return candidates
    }

    private fun normalizeFilePath(file: File): String {
        return file.absoluteFile.normalize().path.replace('\\', '/')
    }

    /**
     * Disambiguates multiple module-scoped candidates by declared package header first,
     * falling back to directory-path matching when declaration metadata is absent.
     */
    private fun narrowCandidatesByPackage(
        candidates: List<CandidateSourceFile>,
        expectedPackageDir: String?,
        declaredPackageCache: MutableMap<String, String>,
    ): List<CandidateSourceFile> {
        if (candidates.size <= 1 || expectedPackageDir == null) {
            return candidates
        }
        fun declaredPackageDir(candidate: CandidateSourceFile): String? {
            val key = candidate.file.stdAbsPath
            val cached = declaredPackageCache.getOrPut(key) {
                readDeclaredPackageDir(candidate.file) ?: UNKNOWN_DECLARED_PACKAGE
            }
            return cached.takeIf { it != UNKNOWN_DECLARED_PACKAGE }
        }

        val declaredExact = candidates.filter { declaredPackageDir(it) == expectedPackageDir }
        if (declaredExact.isNotEmpty()) {
            val unknownDirMatched = candidates.filter {
                declaredPackageDir(it) == null && it.relativeParentDir == expectedPackageDir
            }
            return (declaredExact + unknownDirMatched).distinctBy { it.file.stdAbsPath }
        }

        val notExplicitlyMismatched = candidates.filter { candidate ->
            val declared = declaredPackageDir(candidate)
            declared == null || declared == expectedPackageDir
        }
        if (notExplicitlyMismatched.isEmpty()) {
            return candidates
        }
        val dirMatched = notExplicitlyMismatched.filter { it.relativeParentDir == expectedPackageDir }
        return if (dirMatched.isNotEmpty()) dirMatched else notExplicitlyMismatched
    }

    private fun readDeclaredPackageDir(file: File): String? {
        if (!file.isFile) {
            return null
        }
        return try {
            file.bufferedReader(Charsets.UTF_8).use { reader ->
                var inBlockComment = false
                var nonEmptyLinesScanned = 0
                while (nonEmptyLinesScanned < MAX_PACKAGE_HEADER_LINES) {
                    val rawLine = reader.readLine() ?: break
                    val stripped = stripCommentsFromLine(rawLine, inBlockComment)
                    inBlockComment = stripped.second
                    val line = stripped.first.removePrefix("\uFEFF").trim()
                    if (line.isEmpty()) {
                        continue
                    }
                    nonEmptyLinesScanned++
                    PACKAGE_DECLARATION_REGEX.find(line)?.let { match ->
                        return match.groupValues[1]
                            .replace("`", "")
                            .replace('.', '/')
                    }
                    if (TOP_LEVEL_DECLARATION_REGEX.containsMatchIn(line)) {
                        return ""
                    }
                }
                null
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun stripCommentsFromLine(line: String, startInBlockComment: Boolean): Pair<String, Boolean> {
        val sb = StringBuilder(line.length)
        var inBlock = startInBlockComment
        var i = 0
        while (i < line.length) {
            if (inBlock) {
                if (i + 1 < line.length && line[i] == '*' && line[i + 1] == '/') {
                    inBlock = false
                    i += 2
                } else {
                    i++
                }
            } else if (i + 1 < line.length && line[i] == '/' && line[i + 1] == '*') {
                inBlock = true
                i += 2
            } else if (i + 1 < line.length && line[i] == '/' && line[i + 1] == '/') {
                break
            } else {
                sb.append(line[i])
                i++
            }
        }
        return sb.toString() to inBlock
    }

    private data class CandidateSourceFile(
        val file: File,
        val modules: List<ModuleInfo>,
        val relativeParentDir: String?,
    )

    companion object {
        private const val UNKNOWN_DECLARED_PACKAGE = "\u0000"
        private const val MAX_PACKAGE_HEADER_LINES = 200
        private val PACKAGE_DECLARATION_REGEX = Regex("""^package\s+([A-Za-z0-9_$.`]+)""")
        private val TOP_LEVEL_DECLARATION_REGEX = Regex(
            """^(import|class|interface|object|fun|val|var|enum|record|typealias|sealed|data|value|public|private|internal|protected|abstract|final|open|annotation|expect|actual|inline|suspend)\b""",
        )
    }

    /**
     * Finds source files that need one more compile because Kotlin may resolve old top-level file facade
     * signatures from `.kotlin_module` before using the changed source declaration.
     */
    private fun getTopLevelFacadeEffectedSourcePaths(
        compiledFiles: List<ChangedFile>,
        effectedClassNodes: List<EffectedClassNode>,
    ): Set<String> {
        val sourceEffectNodes = effectedClassNodes.sources
        if (sourceEffectNodes.isEmpty()) {
            return emptySet()
        }
        val extensionClassesByClassPath = mutableMapOf<String, Set<String>>()
        return compiledFiles
            .asSequence()
            .filter { it.type == CompileFile.Type.Java || it.type == CompileFile.Type.Kotlin }
            .filter { changedFile ->
                val matchedNodes = sourceEffectNodes.filter { it.sourceFileName == changedFile.file.name }
                if (matchedNodes.isEmpty()) {
                    return@filter false
                }
                val kotlinClassPath = changedFile.module.buildPathInfo.kotlinClassPath
                val extensionClasses = extensionClassesByClassPath.getOrPut(kotlinClassPath.absolutePath) {
                    val kmModuleMerger = KmModuleMergerForCompilation(kotlinClassPath, logger)
                    kmModuleMerger.loadAndMerge()
                    kmModuleMerger.getExtensionClasses().toSet()
                }
                if (extensionClasses.isEmpty()) {
                    return@filter false
                }
                val isEffectedByTopLevelFacade = matchedNodes.any { node ->
                    node.effectedByClasses.any { extensionClasses.contains(it) }
                }
                if (isEffectedByTopLevelFacade) {
                    logger.debug(
                        "getRecompileFiles: ${changedFile.file.name} is effected by top level facade, " +
                            "extensionClasses=$extensionClasses, effectNodes=$matchedNodes",
                    )
                }
                isEffectedByTopLevelFacade
            }
            .map { it.file.absolutePath }
            .toSet()
    }

    private fun List<EffectedClassNode>.fillMissingSourceFile(moduleInfos: Map<String, ModuleInfo>): List<EffectedClassNode> {
        val existsSourceNode = mutableListOf<EffectedClassNode>()
        val missingSourceNode = mutableListOf<EffectedClassNode>()
        forEach {
            if (it.sourceFileName.endsWith(".kt") || it.sourceFileName.endsWith(".java")) {
                existsSourceNode.add(it)
            } else if (!it.className.contains("\$\$ExternalSyntheticLambda")
                && !it.className.isBootClasspathClass
            ) {
                missingSourceNode.add(it)
            }
        }
        if (missingSourceNode.isEmpty()) {
            return this
        }

        val missingClassNames = missingSourceNode.map { it.className }
        val allDependModules = moduleInfos.values.toList()
        val allDependLibraries = moduleInfos.values
            .flatMap { module -> module.libraryDependencies.map { it.file } }
            .toSet()
            .toList()

        val searchedClassFiles = getClassFilesByName(missingClassNames, allDependModules, allDependLibraries)
        searchedClassFiles.forEach { searchedClassFile ->
            val (className, source) = ClassSourceReader(searchedClassFile.file).read()
            val node = missingSourceNode.find { it.className == className?.classSigName }
            if (node == null || className == null || source == null) {
                return@forEach
            }
            existsSourceNode.add(node.copy(sourceFileName = source))
            missingSourceNode.remove(node)
        }

        return existsSourceNode + missingSourceNode
    }

    private fun getMissingMinifiedClassFiles(
        classNodes: List<EffectedClassNode>,
        moduleInfos: Map<String, ModuleInfo>,
    ): List<ChangedFile> {
        val classNames = classNodes.map { it.className }.distinct()
        val allDependModules = moduleInfos.values.toList()
        val allDependLibraries = moduleInfos.values
            .flatMap { module -> module.libraryDependencies.map { it.file } }
            .toSet()
            .toList()
        return getClassFilesByName(classNames, allDependModules, allDependLibraries)
    }

    private fun getClassFilesByName(
        classNames: List<String>,
        moduleInfo: ModuleInfo,
        moduleInfos: Map<String, ModuleInfo>,
    ): List<ChangedFile> {
        val dependModules = moduleInfo.moduleDependencies.mapNotNull {
            moduleInfos[it.moduleName]
        }
        val dependLibraries = moduleInfo.libraryDependencies.map { it.file }
        val foundInterfaces = getClassFilesByName(classNames, dependModules, dependLibraries)
        if (foundInterfaces.size >= classNames.size) {
            return foundInterfaces
        }

        val remainInterfaces = classNames.filter {
            val expectFileName = File(it.classNameToPath).name
            foundInterfaces.any { foundInterface -> foundInterface.file.name == expectFileName }.not()
        }
        val allDependModules = moduleInfos.values.toList()
        val allDependLibraries = moduleInfos.values
            .flatMap { module -> module.libraryDependencies.map { it.file } }
            .toSet()
            .toList()
        val foundInterfacesInAllModules = getClassFilesByName(remainInterfaces, allDependModules, allDependLibraries)
        return foundInterfaces + foundInterfacesInAllModules
    }

    private fun getClassFilesByName(
        classNames: List<String>,
        dependModules: List<ModuleInfo>,
        dependLibraries: List<File>,
    ): List<ChangedFile> {
        return ClassFileLookupHelper.findClassFilesByName(
            classNames = classNames,
            dependModules = dependModules,
            dependLibraries = dependLibraries,
            tempDir = pathManager.extractedClassesDir,
            logger = logger,
        ).map { lookupResult ->
            ChangedFile(
                type = CompileFile.Type.Class,
                file = lookupResult.file,
                baseDir = lookupResult.baseDir,
                module = lookupResult.module,
            )
        }
    }

}

/**
 * RecompileFiles groups source files/classes/deploy payload that must be recompiled and redexed during compatibility retries.
 */
class RecompileFiles(
    val effectedSourceFiles: List<File>,
    val redexClasses: List<ChangedFile>,
    val juggDeployData: JuggDeployData,
    val topLevelFacadeEffectedSourcePaths: Set<String> = emptySet(),
)
