package com.sickworm.intellij.jugg.compiler

import com.intellij.openapi.Disposable
import com.intellij.openapi.util.Disposer
import com.sickworm.intellij.jugg.apk.ApkFileUnit
import com.sickworm.intellij.jugg.logger.getInstance
import com.sickworm.intellij.jugg.JuggInternalException
import com.sickworm.intellij.jugg.project.info.ModuleInfo
import java.io.File

/**
 * BaseCompiler provides the shared compile template (pre-checks, custom compiler hooks, per-module execution, and result aggregation) for concrete compilers.
 */
abstract class BaseCompiler(val context: ICompileContext, parent: Disposable): ICompiler {

    open val isNeedOutputDirEmpty: Boolean = false

    open val isNeedPrintProgress: Boolean = false

    val logger = context.logger.getInstance(this::class.java.simpleName)

    override val supportedTypes: List<CompileFile.Type> = CompileFile.Type.values().toList()

    open val beforeCompileOrderRange: IntRange = CompileOrder.noOrder
    open val afterCompileOrderRange: IntRange = CompileOrder.noOrder

    init {
        @Suppress("LeakingThis")
        (Disposer.register(parent, this))
    }

    override fun compile(task: CompileTask): CompileResult {
        if (task.isShouldCancel) {
            return task.toCancelResult()
        }

        val startTime = System.currentTimeMillis()
        logger.debug("${this::class.java.simpleName} start")
        checkTypesCanCompile(task)
        checkContextCanCompile(task)
        if (isNeedOutputDirEmpty) {
            checkOutputDirIsEmpty(task)
        }
        if (!task.outputDir.exists()) {
            task.outputDir.mkdirs()
        }

        var result = CompileResult.empty(task)
        val (filteredCompileTask, beforeCustomCompileOutput) = executeBeforeCustomCompilers(beforeCompileOrderRange, task)
        result += beforeCustomCompileOutput
        if (result.isAllSuccess) {
            result += doCompile(filteredCompileTask)
        }
        if (result.isAllSuccess) {
            val afterCustomCompileOutput = executeAfterCustomCompilers(afterCompileOrderRange, filteredCompileTask, result)
            result += afterCustomCompileOutput
        }

        if (!supportedTypes.contains(CompileFile.Type.DexToChangePackageName)) {
            task.notifyCompiled(task.files)
        }

        val costTime = System.currentTimeMillis() - startTime
        logger.debug("${this::class.java.simpleName} compile result: $result")
        if (isNeedPrintProgress && task.files.isNotEmpty()) {
            val finishContent = if (supportedTypes == listOf(CompileFile.Type.Class)) {
                if (task.files.all { it.isDependency} ) {
                    "[" + task.files.joinToString(", ") { it.dependencyName } + "]"
                } else {
                    "classes to DEX"
                }
            } else {
                val itemNames = task.files.map {
                    if (it.isDependency) {
                        return@map when (it.type) {
                            CompileFile.Type.Class -> it.jarDexFileName
                            else -> "${it.dependencyName}/${it.file.name}"
                        }
                    }
                    return@map it.file.name
                }.distinct()
                "[" + itemNames.joinToString(", ") + "]"
            }
            if (result.isAllSuccess) {
                logger.info("Compile $finishContent finished, cost ${costTime}ms.")
            } else {
                logger.warn("Compile $finishContent failed, cost ${costTime}ms.")
            }
        }
        logger.debug("${this::class.java.simpleName} finished, cost ${costTime}ms. isAllSuccess: ${result.isAllSuccess}")
        return result
    }

    open fun doCompile(task: CompileTask): CompileResult {
        return splitModuleAndCompile(task)
    }

    private fun splitModuleAndCompile(task: CompileTask): CompileResult {
        val nonTestTask = CompileTask(task.files.filter { !it.module.isAndroidTestModule }, task.outputDir, task)
        val testTask = CompileTask(task.files.filter { it.module.isAndroidTestModule }, task.outputDir, task)
        var results = CompileResult.empty(task)

        if (nonTestTask.files.isNotEmpty()) {
            results += splitModuleAndCompileOnePass(nonTestTask)
            if (!results.isAllSuccess) {
                return results.quickFailedOthers(task)
            }
        }

        if (testTask.files.isNotEmpty()) {
            results += splitModuleAndCompileOnePass(testTask)
            if (!results.isAllSuccess) {
                return results.quickFailedOthers(task)
            }
        }

        return results
    }

    private fun splitModuleAndCompileOnePass(task: CompileTask): CompileResult {
        val (moduleCompileOrder, fileGroups) = getModuleCompileOrder(task)
        if (moduleCompileOrder.size > 1) {
            logger.debug("going to compile modules with order: ${moduleCompileOrder.map { it.name }}")
        }

        var results = CompileResult(task, emptyList(), emptyList())
        moduleCompileOrder.forEach { moduleInfo ->
            val files = fileGroups[moduleInfo.compileIdentityKey] ?: emptyList()
            if (task.isShouldCancel) {
                return task.toCancelResult()
            }
            val result = doModuleCompile(CompileTask(files, task.outputDir, task), moduleInfo)
            results += result

            if (!results.isAllSuccess) {
                return results.quickFailedOthers(task)
            }
        }
        return results
    }

    private fun getModuleCompileOrder(task: CompileTask): Pair<List<ModuleInfo>, Map<String, List<CompileFile>>> {
        val modulesWithOrder = context.modulesWithOrder
        val resolved = mutableListOf<Pair<ModuleInfo, CompileFile>>()
        val unresolvedFiles = mutableListOf<CompileFile>()
        task.files.forEach { file ->
            val targetModule = resolveCompileModule(file, modulesWithOrder)
            if (targetModule == null) {
                unresolvedFiles.add(file)
            } else {
                resolved.add(targetModule to file)
            }
        }
        val fileGroups = linkedMapOf<String, MutableList<CompileFile>>()
        coalesceSharedAndroidOwners(resolved, modulesWithOrder).forEach { (targetModule, file) ->
            fileGroups.getOrPut(targetModule.compileIdentityKey) { mutableListOf() }.add(file)
        }
        val moduleCompileOrder = modulesWithOrder.filter {
            it.compileIdentityKey in fileGroups
        }.distinctBy { it.compileIdentityKey }
        if (unresolvedFiles.isNotEmpty() || moduleCompileOrder.size != fileGroups.size) {
            logger.debug("Find compile order fails, all modules: size ${context.modules.size}, ${context.modules.map { it.value.moduleRootDir }}")
            logger.debug("Find compile order fails, modulesWithOrder: size ${modulesWithOrder.size}, ${modulesWithOrder.map { it.moduleRootDir }}")
            logger.warn("Jugg going to compiles ${task.files.groupBy { it.module.name }}, but only gets: ${moduleCompileOrder.map { it.name }}")
            throw JuggInternalException.findModuleCompileOrderFailed()
        }

        return moduleCompileOrder to fileGroups
    }

    /**
     * Coalesces multiple modules in the same batch that compile under one unique same-root Android
     * owner (e.g. KMP commonMain + androidMain) so brand-new expect/actual pairs compile together
     * in one invocation while preserving single-source-set isolation.
     */
    private fun coalesceSharedAndroidOwners(
        resolved: List<Pair<ModuleInfo, CompileFile>>,
        modulesWithOrder: List<ModuleInfo>,
    ): List<Pair<ModuleInfo, CompileFile>> {
        val ownerByModuleKey = linkedMapOf<String, ModuleInfo>()
        val modulesByOwnerKey = linkedMapOf<String, MutableSet<String>>()
        resolved.forEach { (module, _) ->
            val owner = resolveSharedAndroidOwner(module, modulesWithOrder) ?: return@forEach
            ownerByModuleKey[module.compileIdentityKey] = owner
            modulesByOwnerKey.getOrPut(owner.compileIdentityKey) { linkedSetOf() }.add(module.compileIdentityKey)
        }
        val coalescedOwnerKeys = modulesByOwnerKey.filterValues { it.size > 1 }.keys
        if (coalescedOwnerKeys.isEmpty()) {
            return resolved
        }
        return resolved.map { (module, file) ->
            val owner = ownerByModuleKey[module.compileIdentityKey]
            if (owner != null && owner.compileIdentityKey in coalescedOwnerKeys) owner to file else module to file
        }
    }

    private fun resolveSharedAndroidOwner(module: ModuleInfo, modulesWithOrder: List<ModuleInfo>): ModuleInfo? {
        if (module.isAndroidTestModule) return null
        if (module.moduleType.isAndroidModule) return module
        if (module.moduleType != ModuleInfo.Type.Unknown) return null
        val rootPath = module.normalizedRootPath
        return modulesWithOrder.filter {
            !it.isAndroidTestModule && it.moduleType.isAndroidModule && it.normalizedRootPath == rootPath
        }.distinctBy { it.compileIdentityKey }.singleOrNull()
    }

    private fun resolveCompileModule(file: CompileFile, modulesWithOrder: List<ModuleInfo>): ModuleInfo? {
        val fileRootPath = file.module.normalizedRootPath
        // Prefer exact source-set match so modules sharing moduleRootDir (e.g. KMP source sets) keep their own config.
        modulesWithOrder.firstOrNull {
            it.name == file.module.name && it.normalizedRootPath == fileRootPath
        }?.let { return it }

        // Fallback by module root for stale ChangedFile.module snapshots without crossing test/main kinds.
        val candidates = modulesWithOrder.filter {
            it.normalizedRootPath == fileRootPath && it.isAndroidTestModule == file.module.isAndroidTestModule
        }
        if (candidates.size == 1) {
            return candidates.single()
        }
        if (candidates.isEmpty()) {
            return null
        }
        return resolveModuleBySourceDir(file.file, candidates)
    }

    private fun resolveModuleBySourceDir(file: File, candidates: List<ModuleInfo>): ModuleInfo? {
        val filePath = file.toPath().toAbsolutePath().normalize()
        val matched = candidates.mapNotNull { candidate ->
            val bestDepth = (candidate.sourceDirs + candidate.kotlinCommonSourceDirs)
                .map { it.toPath().toAbsolutePath().normalize() }
                .filter { filePath.startsWith(it) }
                .maxOfOrNull { it.nameCount }
            bestDepth?.let { candidate to it }
        }
        val maxDepth = matched.maxOfOrNull { it.second } ?: return null
        return matched.filter { it.second == maxDepth }.singleOrNull()?.first
    }

    abstract fun doModuleCompile(task: CompileTask, module: ModuleInfo): CompileResult

    fun splitApkAndCompile(task: CompileTask): CompileResult {
        if (context.isSingleApk) {
            return doApkCompile(task, context.apkInfos.first().files.first())
        }

        val (moduleCompileOrder, fileGroups) = getModuleCompileOrder(task)
        val apkGroups = mutableMapOf<ApkFileUnit, MutableList<CompileFile>>()
        val apkCompileOrder = mutableListOf<ApkFileUnit>()
        moduleCompileOrder.forEach {
            val files = fileGroups[it.compileIdentityKey] ?: emptyList()
            // A module may now belong to multiple APKs. Compile once per APK so resource/manifest/asset
            // stages can emit APK-scoped outputs without losing the original apkPath anchor.
            val apkFiles = context.moduleBelongsApkMap.getAllBelongsApk(it).ifEmpty {
                listOf(context.moduleBelongsApkMap.getBelongsApk(it)!!)
            }
            apkFiles.forEach { apkFile ->
                if (apkFile !in apkCompileOrder) {
                    apkCompileOrder.add(apkFile)
                    apkGroups[apkFile] = files.toMutableList()
                } else {
                    apkGroups[apkFile]!!.addAll(files)
                }
            }
        }
        if (apkCompileOrder.size > 1) {
            logger.debug("going to compile apks with order: ${apkCompileOrder.map { it.apkFile.name }}")
        }

        var results = CompileResult(task, emptyList(), emptyList())
        apkCompileOrder.forEach { apkFile ->
            val files = apkGroups[apkFile] ?: emptyList()
            if (task.isShouldCancel) {
                return task.toCancelResult()
            }
            val result = doApkCompile(CompileTask(files, task.outputDir, task), apkFile)
            results += result

            if (!results.isAllSuccess) {
                return results.quickFailedOthers(task)
            }
        }
        return results
    }

    open fun doApkCompile(task: CompileTask, apkFileUnit: ApkFileUnit): CompileResult {
        // Subclasses use this hook to emit APK-scoped outputs.
        // When a module belongs to multiple APKs, [splitApkAndCompile] will call this once per APK.
        throw JuggInternalException.methodNotImplemented("doApkCompile")
    }

    override fun dispose() = Unit

    private val ModuleInfo.normalizedRootPath: String
        get() = moduleRootDir.absoluteFile.normalize().path

    private val ModuleInfo.compileIdentityKey: String
        get() = "$name@$normalizedRootPath"

    private fun checkTypesCanCompile(task: CompileTask) {
        val invalidFiles = task.files.filter { !supportedTypes.contains(it.type) }
        if (invalidFiles.isNotEmpty()) {
            throw JuggInternalException.compilerNotSupported(this, supportedTypes, invalidFiles)
        }
    }

    open fun checkContextCanCompile(task: CompileTask) {
    }

    private fun checkOutputDirIsEmpty(task: CompileTask) {
        if (!task.outputDir.listFiles().isNullOrEmpty()) {
            throw JuggInternalException.compileOutputDirNotEmpty()
        }
    }

    fun executeBeforeCustomCompilers(
        range: IntRange,
        compileTask: CompileTask,
    ): Pair<CompileTask, CompileResult> {
        val toExecuteCustomCompilers = context.customCompilers.filter { it.order in range }
        if (toExecuteCustomCompilers.isEmpty()) {
            return compileTask to CompileResult.empty(compileTask)
        }

        var filteredCompileTask = compileTask
        var customCompileResult = CompileResult.empty(filteredCompileTask)
        for (customCompiler in toExecuteCustomCompilers) {
            filteredCompileTask = CompileTask(
                customCompiler.consumeFiles(filteredCompileTask.files),
                compileTask.outputDir,
                compileTask,
            )
            try {
                logger.debug("run custom compiler: $customCompiler, order: ${customCompiler.order}")
                val subCompileResult = customCompiler.compile(filteredCompileTask)
                if (subCompileResult.isAllSuccess) {
                    customCompileResult += subCompileResult
                } else {
                    customCompileResult = subCompileResult.quickFailedOthers(compileTask)
                    return filteredCompileTask to customCompileResult.copy(task = compileTask)
                }
            } catch (e: Throwable) {
                logger.debug("custom compiler ${customCompiler::class.java.name} failed", e)
                logger.warn("Custom compiler ${customCompiler::class.java.name} got unexcepted error: ${e.message}")
                logger.warn("Please report to your project admin.")
                customCompileResult = customCompileResult.quickFailedOthers(compileTask)
                return filteredCompileTask to customCompileResult.copy(task = compileTask)
            }
        }
        return filteredCompileTask to customCompileResult.copy(task = compileTask)
    }

    fun executeAfterCustomCompilers(
        range: IntRange,
        compileTask: CompileTask,
        compileResult: CompileResult,
    ): CompileResult {
        val toExecuteCustomCompilers = context.customCompilers.filter { it.order in range }
        if (toExecuteCustomCompilers.isEmpty()) {
            return CompileResult.empty(compileTask)
        }

        if (!compileResult.isAllSuccess) {
            return CompileResult.empty(compileTask)
        }

        val files = compileResult.outputs.mapNotNull { output ->
            output.toCompileFile(context.tempModule)
        }
        val customCompileTask = CompileTask(files, compileTask.outputDir, compileTask)
        val failureTargetTask = if (compileTask.files.isNotEmpty()) compileTask else customCompileTask
        var customCompileResult = CompileResult.empty(customCompileTask)
        for (customCompiler in toExecuteCustomCompilers) {
            try {
                logger.debug("run custom compiler: $customCompiler, order: ${customCompiler.order}")
                val subCompileResult = customCompiler.compile(customCompileTask)
                if (subCompileResult.isAllSuccess) {
                    customCompileResult += subCompileResult
                } else {
                    customCompileResult = subCompileResult.quickFailedOthers(failureTargetTask)
                    return customCompileResult.copy(task = compileTask)
                }
            } catch (e: Throwable) {
                logger.debug("custom compiler ${customCompiler::class.java.name} failed", e)
                logger.warn("Custom compiler ${customCompiler::class.java.name} got unexcepted error: ${e.message}")
                logger.warn("Please report to your project admin.")
                customCompileResult = customCompileResult.quickFailedOthers(failureTargetTask)
                return customCompileResult.copy(task = compileTask)
            }
        }
        return customCompileResult.copy(task = compileTask)
    }
}
