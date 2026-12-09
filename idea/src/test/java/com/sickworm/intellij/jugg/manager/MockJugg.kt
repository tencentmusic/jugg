package com.sickworm.intellij.jugg.manager

import com.sickworm.intellij.jugg.deploy.api.IDevice
import com.android.tools.deploy.proto.Deploy
import com.android.tools.deployer.AdbClient
import com.android.tools.idea.log.LogWrapper
import com.intellij.ide.util.PropertiesComponent
import com.intellij.openapi.module.Module
import com.intellij.openapi.module.ModuleManager
import com.sickworm.intellij.jugg.JuggManager
import com.sickworm.intellij.jugg.apk.ApkInfo
import com.sickworm.intellij.jugg.compiler.CompileOutput
import com.sickworm.intellij.jugg.compiler.ICompileContext
import com.sickworm.intellij.jugg.compiler.MockitoFixer
import com.sickworm.intellij.jugg.compiler.custom.CustomCompilerManager
import com.sickworm.intellij.jugg.deploy.AdbCmdHelper
import com.sickworm.intellij.jugg.deploy.DeployFileManager
import com.sickworm.intellij.jugg.deploy.DeployHistoryManager
import com.sickworm.intellij.jugg.deploy.DeployStateManager
import com.sickworm.intellij.jugg.deploy.IDeployHistoryManager
import com.sickworm.intellij.jugg.deploy.IDeployTargetManager
import com.sickworm.intellij.jugg.deploy.IDeviceAdb
import com.sickworm.intellij.jugg.deploy.IHostDeployStateResolver
import com.sickworm.intellij.jugg.deploy.JuggDeployState
import com.sickworm.intellij.jugg.deploy.JuggRunningTaskStatusManager
import com.sickworm.intellij.jugg.deploy.cache.JuggDeploymentCacheStore
import com.sickworm.intellij.jugg.deploy.IdeaDeviceAdb
import com.sickworm.intellij.jugg.deploy.instrument.AndroidTestRunSpec
import com.sickworm.intellij.jugg.deploy.run.AsDeployerCompat
import com.sickworm.intellij.jugg.deploy.run.DeployOptions
import com.sickworm.intellij.jugg.deploy.run.IdeDeployState
import com.sickworm.intellij.jugg.deploy.run.JuggDeployerHelper
import com.sickworm.intellij.jugg.deploy.run.JuggDeploymentService
import com.sickworm.intellij.jugg.deploy.run.LegacyDeviceAdapter
import com.sickworm.intellij.jugg.deploy.run.TestDeployEnvironment
import com.sickworm.intellij.jugg.ide.JuggRunConfigurationOptions
import com.sickworm.intellij.jugg.ide.logic.toCompileOptions
import com.sickworm.intellij.jugg.logger.JuggLogger
import com.sickworm.intellij.jugg.mock.AdbDeviceHelper
import com.sickworm.intellij.jugg.mock.AssembleAndroidProjectOnce
import com.sickworm.intellij.jugg.mock.JuggMockProject
import com.sickworm.intellij.jugg.mock.MockAndroidProfilerDownloader
import com.sickworm.intellij.jugg.mock.MockFileChangesDetector
import com.sickworm.intellij.jugg.mock.androidApkPackage
import com.sickworm.intellij.jugg.mock.context
import com.sickworm.intellij.jugg.mock.logger
import com.sickworm.intellij.jugg.mock.projectInfo
import com.sickworm.intellij.jugg.compiler.context.CompileContextManager
import com.sickworm.intellij.jugg.compiler.context.CompileEnvironmentSource
import com.sickworm.intellij.jugg.compiler.context.IdeaProjectModelSource
import com.sickworm.intellij.jugg.project.change.FileChangesHandler
import com.sickworm.intellij.jugg.project.runtime.JuggPathManager
import com.sickworm.intellij.jugg.project.runtime.RuntimeInfo
import com.sickworm.intellij.jugg.project.runtime.TaskRunnerManager
import com.sickworm.intellij.jugg.project.dependency.GradleProjectInfoLocalFetchManager
import com.sickworm.intellij.jugg.project.dependency.IDependencyChangeManager
import com.sickworm.intellij.jugg.project.dependency.create
import com.sickworm.intellij.jugg.server.JuggServer
import com.sickworm.intellij.jugg.runtime.HostTaskExecutor
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import org.jetbrains.kotlin.utils.addToStdlib.measureTimeMillisWithResult
import org.mockito.Mockito.doReturn
import org.mockito.Mockito.mock
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class MockJugg(
    val projectDir: File = projectInfo.projectRoot,
    private val compileCommand: String = "./gradlew :app:assembleDebug",
    private val isIdeSynced: Boolean = false,
    private val outputApkName: String = projectInfo.apkPath,
    private val baselineCompileCommand: List<String>? = null,
) {

    lateinit var project: JuggMockProject
    lateinit var juggManager: JuggManager
    lateinit var pathManager: JuggPathManager
    lateinit var fileChangesHandler: FileChangesHandler
    lateinit var fileChangesDetector: MockFileChangesDetector
    lateinit var deployTargetManager: IDeployTargetManager
    lateinit var compileContextManager: CompileContextManager
    lateinit var juggDeployerHelper: JuggDeployerHelper
    lateinit var deployHistoryManager: IDeployHistoryManager
    lateinit var deployFileManager: DeployFileManager
    lateinit var deployStateManager: DeployStateManager
    lateinit var dependencyChangeManager: IDependencyChangeManager
    lateinit var taskRunnerManager: TaskRunnerManager
    lateinit var gradleProjectInfoLocalFetchManager: GradleProjectInfoLocalFetchManager
    lateinit var customCompilerManager: CustomCompilerManager
    private val coroutineScope = TestScope(UnconfinedTestDispatcher())

    private val adbDeviceHelper = AdbDeviceHelper()
    private var currentApkInfos = projectInfo.apkInfos

    private val ideDeployStateHelper = object : IHostDeployStateResolver {
        override fun resolve(device: IDevice?, packageName: String?): IdeDeployState {
            return if (adbDeviceHelper.hasLaunchedApp(packageName!!)) {
                IdeDeployState.ok
            } else {
                IdeDeployState.appNotRunningOrNotDebuggable
            }
        }
    }

    companion object {
        init {
            MockitoFixer.tryFix()
        }

        fun compileFile(projectDir: String, file: String): List<CompileOutput> {
            val jugg = MockJugg(File(projectDir))
            jugg.loadFromHistory()
            jugg.deployStateManager.updateDeployState()
            if (!jugg.deployStateManager.deployState.isReadyIncCompile) {
                throw IllegalStateException("no history, exit")
            }
            jugg.notifyFileChanges(listOf(File(file)))
            jugg.compileChangedFiles()

            checkCompileStatus(jugg)
            return jugg.deployFileManager.getStagingFiles()
        }

        private fun checkCompileStatus(jugg: MockJugg) {
            val uncompiledFiles = jugg.deployFileManager.getUncompiledFiles()
            assertEquals(0, uncompiledFiles.size, "not all files are compiled")

            val stagingFiles = jugg.deployFileManager.getStagingFiles()
            assertTrue(stagingFiles.isNotEmpty(), "no staging files")
        }

    }

    init {
        adbDeviceHelper.init()
        baselineCompileCommand?.let {
            AssembleAndroidProjectOnce.ensure(compileCommand = it, forceAssemble = true)
        }
        renewComponents()
        renewManager()
        juggManager.updateDeployState()
    }

    fun resetAllState() {
        pathManager.juggRootDir.deleteRecursively()
        currentApkInfos = projectInfo.apkInfos
        renewComponents(isMockCompileContextManager = false)
        renewManager()
        juggManager.updateDeployState()
    }

    fun loadFromHistory() {
        renewComponents(isMockCompileContextManager = false)
        renewManager()
        juggManager.recoverDeployContext()
        deployFileManager.reset()
        coroutineScope.advanceUntilIdle()
    }

    /**
     * Init adb client.
     * Must call this method if you need real device deploy.
     */
    fun waitingLaunchAppAndCheck() {
        val device = adbDeviceHelper.waitingForDeviceOfLaunchedApp(androidApkPackage)
        assertNotNull(device, "can not find $androidApkPackage on any device")

        val logger = LogWrapper(logger)
        val adb = AdbClient(device, logger)

        // ddmlib registers a launched client asynchronously and the app can be restarted right after
        // launch, so wait until the ABI resolves instead of sampling a single instant.
        assertEquals(Deploy.Arch.ARCH_64_BIT, waitForLaunchedAppArch(adb))
    }

    private fun waitForLaunchedAppArch(adb: AdbClient, timeoutMs: Long = 10_000L): Deploy.Arch {
        val deadline = System.currentTimeMillis() + timeoutMs
        var arch = Deploy.Arch.ARCH_UNKNOWN
        while (System.currentTimeMillis() < deadline) {
            val pids = adb.getPids(androidApkPackage).ifEmpty {
                listOf(adbDeviceHelper.getPidOfLaunchedApp(androidApkPackage))
                    .filter { it > 0 }
            }
            if (pids.isNotEmpty()) {
                assertEquals(1, pids.size, "app should own exactly one process")
                arch = adb.getArch(pids)
                if (arch != Deploy.Arch.ARCH_UNKNOWN) {
                    return arch
                }
            }
            Thread.sleep(200)
        }
        return arch
    }

    /**
     * Deploy changes to device connected by adb.
     */
    fun deploy() {
        deploy(null, enableAndroidTest = false)
    }

    fun deployAndroidTest(spec: AndroidTestRunSpec) {
        deploy(spec, enableAndroidTest = true)
    }

    fun deployAppWithAndroidTestEnabled() {
        deploy(null, enableAndroidTest = true)
    }

    /**
     * Deploy the currently compiled incremental artifacts, then run an androidTest spec.
     */
    fun deployCompiledAndroidTest(spec: AndroidTestRunSpec) {
        val devices = deployTargetManager.getSelectedDevices()
        assertEquals(1, devices.size, "androidTest deploy expects exactly one device")
        val result = juggDeployerHelper.deploy(
            DeployOptions(
                device = devices.first(),
                isLastDevice = true,
                androidTestRunSpec = spec,
            )
        )
        assertTrue(result.isSuccess, result.failedReason ?: "androidTest incremental deploy failed")
        juggManager.updateDeployState()
    }

    /** Deploy the currently compiled app artifacts without starting another compile round. */
    fun deployCompiledApp() {
        val devices = deployTargetManager.getSelectedDevices()
        assertEquals(1, devices.size, "app deploy expects exactly one device")
        deployHistoryManager.beforeIncrementalCompile(deployFileManager.getUndeployedFiles())
        val result = juggDeployerHelper.deploy(DeployOptions(device = devices.first(), isLastDevice = true))
        assertTrue(result.isSuccess, result.failedReason ?: "app incremental deploy failed")
        waitingLaunchAppAndCheck()
        juggManager.updateDeployState()
    }

    private fun deploy(androidTestRunSpec: AndroidTestRunSpec?, enableAndroidTest: Boolean) {
        // In this state, Jugg will wait app launched, so we need to update state asynchronously
        val shouldUpdateStateAsync = deployStateManager.deployState.state == JuggDeployState.State.READY_INCREMENTAL_COMPILE
        if (shouldUpdateStateAsync) {
            Thread {
                adbDeviceHelper.waitingForDeviceOfLaunchedApp(projectInfo.packageName)
                juggManager.updateDeployState()
            }.start()
        }

        juggManager.runTask(createRunOptions(enableAndroidTest), null, null, androidTestRunSpec)
        if (androidTestRunSpec == null) {
            waitingLaunchAppAndCheck()
        }
        juggManager.updateDeployState()
    }

    /** Cached device-to-host clock offset in seconds (deviceTime - hostTime). */
    private val deviceTimeOffset: Long by lazy {
        try {
            val process = ProcessBuilder(adbCommand("shell", "date", "+%s")).start()
            val deviceTime = String(process.inputStream.readBytes()).trim().toLong()
            process.waitFor()
            deviceTime - System.currentTimeMillis() / 1000
        } catch (_: Exception) {
            0L
        }
    }

    fun readLogcatSince(timestamp: Long, vararg filters: String): String {
        val correctedTimestamp = timestamp + deviceTimeOffset
        val filterArgs = filters.flatMap { listOf("-s", it) }.toTypedArray()
        val process = ProcessBuilder(adbCommand(
            "logcat", "-d", "-v", "epoch", "-T", correctedTimestamp.toString(), *filterArgs,
        )).start()
        val output = String(process.inputStream.readBytes())
        val error = String(process.errorStream.readBytes())
        process.waitFor()
        return output + error
    }

    fun adbCommand(vararg arguments: String): List<String> {
        val serial = adbDeviceHelper.getSelectedDeviceList().singleOrNull()?.serialNumber
        return buildList {
            add("adb")
            if (serial != null) {
                add("-s")
                add(serial)
            }
            addAll(arguments)
        }
    }

    fun readLatestProjectLog(): String {
        return File(pathManager.logDir, "compile_latest.log").takeIf { it.exists() }?.readText().orEmpty()
    }

    fun readProjectLogsSince(timestamp: Long): String {
        return pathManager.logDir.listFiles().orEmpty()
            .filter { it.name.startsWith("compile_") && !it.name.startsWith("compile_latest") }
            .filter { it.lastModified() >= timestamp }
            .sortedBy { it.lastModified() }
            .joinToString("\n") { it.readText() }
    }

    /**
     * Just simply mark changes as full compiled. Use this we don't need an android device to run tests.
     */
    fun dryFullCompile() {
        renewComponents(isMockCompileContextManager = false)
        renewManager()
        juggManager.initIncrementalCompileAfterFullBuild(
            System.currentTimeMillis(),
            createRunOptions(enableAndroidTest = false).toCompileOptions(pathManager),
        )
        juggManager.updateDeployState()
    }

    /**
     * Just simply mark changes as deployed. Use this we don't need an android device to run tests.
     */
    fun dryDeploy() {
        val deployData = deployFileManager.getDeployData()
        deployFileManager.commit(deployData)
    }

    /**
     * reset deploy state
     */
    fun resetDeploy() {
        deployFileManager.reset(null)
    }

    /**
     * Notify that some files have changed and Jugg will compile it.
     */
    fun notifyFileChanges(file: List<File>) {
        fileChangesDetector.notifyFileChanges(file)
    }

    fun compileChangedFiles() {
        juggManager.compileChanges()
    }

    private fun createRunOptions(enableAndroidTest: Boolean): JuggRunConfigurationOptions {
        return JuggRunConfigurationOptions().also {
            it.compileCommand = compileCommand
            it.outputApkName = outputApkName
            it.enableAndroidTest = enableAndroidTest
        }
    }

    private fun renewComponents(isMockCompileContextManager: Boolean = true) {
        project = JuggMockProject(projectDir)
        val moduleManager = mock(ModuleManager::class.java)
        doReturn(arrayOf<Module>()).`when`(moduleManager).modules
        project.registerService(ModuleManager::class.java, moduleManager)

        pathManager = JuggPathManager(projectDir)
        JuggLogger.register(project, pathManager.logDir)

        deployTargetManager = object: IDeployTargetManager {

            override fun setApks(apks: List<ApkInfo>) {
                currentApkInfos = apks
            }

            override fun getApks(): List<ApkInfo> {
                return currentApkInfos
            }

            override fun getSelectedDevices(): List<IDevice> {
                return adbDeviceHelper.getSelectedDeviceList().map(::LegacyDeviceAdapter)
            }

            override fun getConnectedDevices(): List<IDevice> {
                return adbDeviceHelper.getDeviceList().map(::LegacyDeviceAdapter)
            }

            override fun createDeviceAdb(device: IDevice): IDeviceAdb = throw UnsupportedOperationException()

            override fun startApp(device: IDevice): Boolean {
                AdbCmdHelper(device, logger).startDefaultApp(projectInfo.packageName, currentApkInfos)
                return true
            }

            override fun restartApp(device: IDevice): Boolean {
                AdbCmdHelper(device, logger).startDefaultApp(projectInfo.packageName, currentApkInfos)
                return true
            }

            override fun stopApp(device: IDevice): Boolean {
                AdbCmdHelper(device, logger).stopApp(projectInfo.packageName)
                return true
            }

            override fun isAppForeground(device: IDevice): Boolean {
                return AdbCmdHelper(device, logger).isAppForeground(projectInfo.packageName)
            }

            override fun getPackageName(): String {
                return projectInfo.packageName
            }
        }

        fileChangesHandler = FileChangesHandler(pathManager.projectDir, pathManager.juggRootDir, logger)
        fileChangesDetector = MockFileChangesDetector()

        deployHistoryManager = DeployHistoryManager(pathManager, fileChangesHandler, logger)
        deployStateManager = DeployStateManager(
            deployTargetManager,
            deployHistoryManager,
            ideDeployStateHelper,
            logger,
        )
        dependencyChangeManager = IDependencyChangeManager.create(logger)

        val juggServer = JuggServer(project.name, JuggPathManager(File(project.basePath)), coroutineScope, RuntimeInfo("idea", "test", "test", "test"), logger)
        customCompilerManager = CustomCompilerManager(pathManager.projectDir, pathManager.customCompilerDir, juggServer, logger)
        taskRunnerManager = TaskRunnerManager(
            logger,
            deployStateManager,
            juggServer,
            HostTaskExecutor(project),
            pathManager,
            "idea",
            "test",
            coroutineScope,
        )
        deployFileManager = DeployFileManager(pathManager, taskRunnerManager, logger)
        val deploymentService = JuggDeploymentService(
            pathManager,
            JuggDeploymentCacheStore(pathManager.deploymentCacheDbFile, taskRunnerManager),
            AsDeployerCompat,
        )

        if (isMockCompileContextManager) {
            compileContextManager = mock(CompileContextManager::class.java)
            doReturn(context.copy(tempCompileDir = File(pathManager.compileRootDir, "compiled"))).`when`(compileContextManager).compileContext
        } else {
            val compileModuleManager = mock(ModuleManager::class.java)
            doReturn(emptyArray<com.intellij.openapi.module.Module>()).`when`(compileModuleManager).modules
            val projectModelSource = IdeaProjectModelSource(
                project,
                pathManager,
                moduleManager = compileModuleManager,
                logger = JuggLogger.getInstance(project, "IdeaProjectModelSource"),
            )
            compileContextManager = CompileContextManager(
                pathManager = pathManager,
                projectModelSource = projectModelSource,
                deployFileManager = deployFileManager,
                deployHistoryManager = deployHistoryManager,
                customCompilerManager = customCompilerManager,
                compileEnvironmentSource = CompileEnvironmentSource(
                    context.androidHome,
                    buildTestCompileEnv(context.androidHome),
                ),
                scene = ICompileContext.Scene.IDE,
                logger = JuggLogger.getInstance(project, "CompileContextManager"),
            )
        }

        val installersRoot = run {
            val downloader = MockAndroidProfilerDownloader()
            val (costTime, isInPlace) = measureTimeMillisWithResult { downloader.makeSureComponentIsInPlace() }
            println("makeSureComponentIsInPlace cost ${costTime}ms")
            assertTrue(isInPlace)
            downloader.installerFilePath.absolutePath
        }
        juggDeployerHelper = JuggDeployerHelper(
            deployTargetManager = deployTargetManager,
            deployFileManager = deployFileManager,
            deployHistoryManager = deployHistoryManager,
            deployStateManager = deployStateManager,
            dependencyChangeManager = dependencyChangeManager,
            juggRunningTaskStatusManager = JuggRunningTaskStatusManager(),
            compileContextManager = compileContextManager,
            juggServer = juggServer,
            taskRunnerManager = taskRunnerManager,
            logger = logger,
            deploymentService = deploymentService,
            environment = TestDeployEnvironment(
                AsDeployerCompat, installersRoot = installersRoot,
                adbFactory = { device, deployLogger -> IdeaDeviceAdb(device, deployLogger) },
            ),
        )

        gradleProjectInfoLocalFetchManager = GradleProjectInfoLocalFetchManager(
            pathManager,
            compileContextManager,
            taskRunnerManager,
            dependencyChangeManager,
            deployHistoryManager,
            CompileEnvironmentSource(context.androidHome, buildTestCompileEnv(context.androidHome)),
            logger,
        )

        JuggLogger.listenProjectLog(project, logger)
    }

    private fun buildTestCompileEnv(androidHome: File): List<String> {
        val env = LinkedHashMap(System.getenv())
        if (env["JAVA_HOME"].isNullOrBlank()) {
            System.getProperty("java.home")?.takeIf { it.isNotBlank() }?.let { env["JAVA_HOME"] = it }
        }
        env["ANDROID_HOME"] = androidHome.path
        return env.map { (key, value) -> "$key=$value" }
    }

    private fun renewManager() {
        if (isIdeSynced) {
            PropertiesComponent.getInstance(project).setValue(
                "lastSyncSuccessTime_${AsDeployerCompat.ideVersion}",
                System.currentTimeMillis().toString(),
            )
        }
        juggManager = JuggManager(
            project,
            coroutineScope = coroutineScope,
            pathManager = pathManager,
            fileChangesHandler = fileChangesHandler,
            fileChangesDetector = fileChangesDetector,
            deployTargetManager = deployTargetManager,
            compileContextManager = compileContextManager,
            deployFileManager = deployFileManager,
            juggDeployerHelper = juggDeployerHelper,
            deployStateManager = deployStateManager,
            deployHistoryManager = deployHistoryManager,
            dependencyChangeManager = dependencyChangeManager,
            taskRunnerManager = taskRunnerManager,
            gradleProjectInfoLocalFetchManager = gradleProjectInfoLocalFetchManager,
        )

//        juggManager.init() // init will call initProjectInfo(true) and module cache is overridden by MockJugg
        AsDeployerCompat.init(JuggLogger.getInstance(project, "AsDeployerCompat"))
    }
}
