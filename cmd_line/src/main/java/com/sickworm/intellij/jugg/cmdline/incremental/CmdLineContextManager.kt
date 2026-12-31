package com.sickworm.intellij.jugg.cmdline.incremental

import com.sickworm.intellij.jugg.cmdline.CiProjectModel
import com.sickworm.intellij.jugg.cmdline.CmdLineTaskRuntime
import com.sickworm.intellij.jugg.cmdline.createBaselineConstRefEngine
import com.sickworm.intellij.jugg.cmdline.loadCiProjectModel
import com.intellij.openapi.Disposable
import com.intellij.openapi.diagnostic.Logger
import com.sickworm.intellij.jugg.compiler.CompileResult
import com.sickworm.intellij.jugg.compiler.ICompileContext
import com.sickworm.intellij.jugg.compiler.IIncrementalCompileRetryResolver
import com.sickworm.intellij.jugg.compiler.custom.CustomCompilerManager
import com.sickworm.intellij.jugg.deploy.*
import com.sickworm.intellij.jugg.compiler.context.BaseCompileContext
import com.sickworm.intellij.jugg.ide.bean.JuggSettings
import com.sickworm.intellij.jugg.project.change.FileChangesHandler
import com.sickworm.intellij.jugg.project.runtime.JuggPathManager
import com.sickworm.intellij.jugg.project.info.JuggProjectInfo
import com.sickworm.intellij.jugg.project.info.ProjectInfoRelocator
import kotlinx.coroutines.CoroutineScope
import java.io.File

/**
 * Convert base build context to source compile context
 */
class CmdLineContextManager(
    private val pathManager:JuggPathManager,
    coroutineScope: CoroutineScope,
    private val logger: Logger,
) {

    private val runtime = CmdLineTaskRuntime(pathManager, coroutineScope, logger)
    val deployStateManager = runtime.deployStateManager
    val taskRunnerManager = runtime.taskRunnerManager
    val juggServer = runtime.juggServer

    val disposer = object : Disposable {
        override fun dispose() {
            customCompilerManager.close()
            runtime.dispose()
            deployFileManager.dispose()
        }
    }

    val fileChangesHandler = FileChangesHandler(
        pathManager.projectDir,
        pathManager.juggRootDir,
        logger,
    )

    private val constRefEngine = pathManager.createBaselineConstRefEngine(taskRunnerManager, logger)

    val deployFileManager = DeployFileManager(
        pathManager,
        taskRunnerManager,
        logger,
        constRefEngine,
    )

    val dependencyMissingResolver = object : IIncrementalCompileRetryResolver {
        override fun resolve(compileResult: CompileResult): Boolean {
            return false
        }
    }

    val customCompilerManager = CustomCompilerManager(pathManager.projectDir, pathManager.customCompilerDir, juggServer, logger)

    private val deployHistoryManager = DeployHistoryManager(pathManager, fileChangesHandler, logger)

    lateinit var compileContext: ICompileContext

    /**
     * Lets const-ref impact queries cover every repository of the baseline project. It opens the baseline
     * index, so only commands that compile call it after [init].
     */
    fun registerConstRefSourceDirs() {
        if (JuggSettings.isEnableConstRefTasks) {
            constRefEngine.registerSourceDirs(compileContext.modules.values.flatMap { it.sourceDirs })
        }
    }

    fun init(initializeApkData: Boolean = true): ICompileContext {
        juggServer.initialize()
        compileContext = createCompileContext(initializeApkData)
        return compileContext
    }

    private fun createCompileContext(initializeApkData: Boolean): ICompileContext {
        val envValue = System.getenv("ANDROID_HOME")?.takeIf { it.isNotBlank() }
            ?: System.getenv("ANDROID_SDK_ROOT")?.takeIf { it.isNotBlank() }
            ?: throw IncrementalException("Environment variable ANDROID_HOME (or ANDROID_SDK_ROOT) is not set.")
        val androidHome = File(envValue)
        if (!androidHome.exists()) {
            throw IncrementalException("Environment variable ANDROID_HOME($androidHome) not exists.")
        }

        val cmdCompileEnv = System.getenv().entries
            .map {
                "${it.key}=${it.value}"
            }
            .toMutableList()

        val compileContextDb = CompileContextDb(
            juggRootDir = pathManager.juggRootDir,
            dbDir = pathManager.compileContextDbDir,
            logger = logger,
        )
        val compileContextInfo = compileContextDb.getCompileBuildPathInfoFromDb()
            ?: throw IncrementalException("Argument 'baseBuildJuggRootDir' invalid, can get compile history in it.")
        if (compileContextInfo.apkInfos.isEmpty()) {
            throw IncrementalException("Argument 'baseBuildJuggRootDir' invalid, can not found apk infos in it.")
        }

        val historyProjectDir = deployHistoryManager.historyProjectDir
            ?: throw IncrementalException("Can not found history project dir, please run 'base' command first.")
        val historyJuggRootDir = File(historyProjectDir, "build/jugg")

        val ciProjectModel = getProjectModel()
        val relocatedProjectInfo = ProjectInfoRelocator.relocateForCi(
            projectInfo = ciProjectModel.projectInfo,
            historyProjectDir = historyProjectDir,
            targetProjectDir = pathManager.projectDir,
            historyJuggRootDir = historyJuggRootDir,
            targetJuggRootDir = pathManager.juggRootDir,
        )
        val modules = relocatedProjectInfo.modules
        val includedBuildModuleRoots = modules
            .filterKeys { it in ciProjectModel.includedModuleNames }
            .values
            .mapTo(linkedSetOf()) { it.moduleRootDir }

        val baseContext = BaseCompileContext(
            logger = logger,
            androidHome = androidHome,
            tempCompileDir = File(pathManager.compileRootDir, "compiled"),
            tempModuleDir = File(pathManager.compileRootDir, "temp_module"),
            modules = modules,
            projectDir = pathManager.projectDir,
            agpR8Classpath = relocatedProjectInfo.agpR8Classpath,
            deployFileManager = deployFileManager,
            deployHistoryManager = deployHistoryManager,
            incrementalDataDir = File(pathManager.compileRootDir, "incremental"),
            cmdCompileEnv = cmdCompileEnv,
            apkInfos = compileContextInfo.apkInfos,
            scene = ICompileContext.Scene.INCREMENTAL_APK,
            customCompilerManager = customCompilerManager,
            includedBuildModuleRoots = includedBuildModuleRoots,
        )

        fileChangesHandler.init(baseContext)
        if (initializeApkData) {
            deployFileManager.init(baseContext.apkInfos, emptyList(), null)
            deployFileManager.updateModuleInfos(
                baseContext.modules,
                baseContext.mappingFile,
                initializeConstRefScan = false,
            )
        }
        return baseContext
    }

    private fun getProjectModel(): CiProjectModel = loadCiProjectModel(pathManager, logger, skipVersionCheck = true)

}
