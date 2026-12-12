package com.sickworm.intellij.jugg.project.dependency

import com.intellij.openapi.diagnostic.Logger
import com.sickworm.intellij.jugg.gradle.compile.CmdExecutor
import com.sickworm.intellij.jugg.gradle.compile.CompileProjectCommand
import com.sickworm.intellij.jugg.gradle.compile.GradleScriptWriter
import com.sickworm.intellij.jugg.compiler.BuildTarget
import com.sickworm.intellij.jugg.logger.TimeLogger
import com.sickworm.intellij.jugg.logger.getInstance
import com.sickworm.intellij.jugg.compiler.context.CompileContextManager
import com.sickworm.intellij.jugg.compiler.context.ICompileEnvironmentSource
import com.sickworm.intellij.jugg.project.runtime.JuggPathManager
import com.sickworm.intellij.jugg.project.runtime.TaskRunnerManager
import com.sickworm.intellij.jugg.deploy.IDeployHistoryManager
import com.sickworm.intellij.jugg.project.info.JuggProjectInfo
import java.text.SimpleDateFormat
import java.util.*
import java.util.concurrent.CountDownLatch

/**
 * Trigger [update] to get [JuggProjectInfo] if build file is changed.
 * Only run when [markIsNeedUpdate] to true.
 */
class GradleProjectInfoLocalFetchManager(
    private val pathManager: JuggPathManager,
    private val compileContextManager: CompileContextManager,
    private val taskRunnerManager: TaskRunnerManager,
    private val dependencyChangeManager: IDependencyChangeManager,
    private val deployHistoryManager: IDeployHistoryManager,
    private val compileEnvironmentSource: ICompileEnvironmentSource,
    loggerArg: Logger,
): AutoCloseable {

    private val logger = loggerArg.getInstance("GradleProjectInfoLocalFetchManager")

    var isNeedUpdate: Boolean
        get() = pathManager.markProjectInfoNeedUpdateFlagFile.exists() || !pathManager.gradleProjectInfoFile.exists()
        private set(value) {
            val markFile = pathManager.markProjectInfoNeedUpdateFlagFile
            if (value) {
                if (!markFile.exists()) {
                    markFile.parentFile.mkdirs()
                    markFile.createNewFile()
                }
            } else {
                markFile.delete()
            }
        }

    // JSON snapshot only. Incremental compile still requires FullBuildInfo and a finished missing-snapshot rebuild.
    val isProjectInfoAvailable: Boolean get() = pathManager.gradleProjectInfoFile.exists()

    val isIncrementalCompileAvailable: Boolean
        get() = isProjectInfoAvailable
                && deployHistoryManager.getFullBuildInfo()?.compileCommand != null
                && !isRebuildingMissingProjectInfo

    private var isUpdating: Boolean = false
    @Volatile
    var isRebuildingMissingProjectInfo: Boolean = false
        private set
    private var pendingUpdate: Pair<String?, BuildTarget>? = null
    private var isNeedWaitAfterRemoteCompile = false
    private var isClosed = false

    @Volatile
    private var updateCompletion = CountDownLatch(0)

    private val cmdExecutor = CmdExecutor(logger, isLogAllDebug = true)

    /**
     * Mark as true when:
     * 1. build file changed
     * Mark as failed when:
     * 1. build file revert to no changes
     * 2. IDE sync finished (runtime and annotation processor won't update, we don't use these to do incremental compile for now)
     * 3. Local build finished
     * 4. Local fetch[update] finished
     */
    fun markIsNeedUpdate(isNeedUpdate: Boolean, lastBuildModifiedTime: Long = Long.MAX_VALUE) {
        val gradleProjectInfoFileLastModifiedTime = pathManager.gradleProjectInfoFile.lastModified()
        val ideProjectInfoFileLastModifiedTime = pathManager.ideProjectInfoFile.lastModified()
        logger.debug("markIsNeedUpdate $isNeedUpdate, " +
                "lastBuildModifiedTime: ${lastBuildModifiedTime.timeStampToTime()}, " +
                "gradleLastModifiedTime: ${gradleProjectInfoFileLastModifiedTime.timeStampToTime()}, " +
                "ideLastModifiedTime: ${ideProjectInfoFileLastModifiedTime.timeStampToTime()}")
        if (isNeedUpdate) {
            if (gradleProjectInfoFileLastModifiedTime > lastBuildModifiedTime) {
                logger.debug("gradle project info already update after last build file modified, ignore")
                return
            }
            // still need updates, because gradle project has unique infos we need
//            if (ideProjectInfoFileLastModifiedTime > lastBuildModifiedTime) {
//                logger.debug("ide project info already update after last build file modified, ignore")
//                return
//            }
        }
        this.isNeedUpdate = isNeedUpdate
    }

    /**
     * Trigger when:
     * 1. init compile finished after project opened/build finished
     * 2. start remote compile
     */
    fun runUpdateIfNeeded(
        isForce: Boolean = false,
        specificCompileCommand: String? = null,
        buildTarget: BuildTarget = deployHistoryManager.getFullBuildInfo()?.buildTarget ?: BuildTarget.APP,
        shouldWaitForRemoteInit: Boolean = false,
    ) {
        val completion = synchronized(this) {
            if (isClosed) return

            // make sure we have checked the gradle project info data
            // gradleProjectInfoFile will be deleted if data is invalid
            compileContextManager.ensureInitProjectInfoIfAvailable()

            logger.debug("runUpdateIfNeeded isNeedUpdate $isNeedUpdate, isUpdating $isUpdating, isForce: $isForce")
            if (!isForce && !isNeedUpdate) {
                logger.debug("no need execute update, exit")
                return
            }

            if (isUpdating) {
                if (isForce) {
                    pendingUpdate = specificCompileCommand to buildTarget
                    if (shouldWaitForRemoteInit) {
                        isNeedWaitAfterRemoteCompile = true
                    }
                }
                logger.debug("project info is updating, exit")
                return
            }

            isUpdating = true
            isRebuildingMissingProjectInfo = !isProjectInfoAvailable
            pendingUpdate = specificCompileCommand to buildTarget
            if (shouldWaitForRemoteInit) {
                isNeedWaitAfterRemoteCompile = true
            }
            CountDownLatch(1).also { updateCompletion = it }
        }
        try {
            // Submit outside the monitor so synchronous host executors do not block close().
            taskRunnerManager.runTaskSafe(
                "Update project info from gradle",
                { processUpdates(completion) },
                isBlockIncrementalCompile = false,
                onFinished = Runnable { finishUpdates(completion) },
            )
        } catch (e: Throwable) {
            finishUpdates(completion)
            throw e
        }
    }

    /** Waits for the remote-init refresh and returns false when shutdown or interruption cancels it. */
    fun waitForRemoteInitUpdate(): Boolean {
        val shouldWait = synchronized(this) {
            if (isClosed) return false
            isNeedWaitAfterRemoteCompile.also { isNeedWaitAfterRemoteCompile = false }
        }
        if (!shouldWait) {
            return true
        }
        return waitForLatestUpdate("remote compile")
    }

    /** Waits until the active project info refresh and any queued replacement refresh finish. */
    fun waitForCurrentUpdate() {
        waitForLatestUpdate("current")
    }

    private fun waitForLatestUpdate(reason: String): Boolean {
        while (true) {
            val completion = updateCompletion
            if (completion.count > 0) {
                logger.debug("waiting for $reason project info update")
            }
            try {
                completion.await()
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                logger.debug("wait for $reason project info update interrupted", e)
                return false
            }
            synchronized(this) {
                if (isClosed) return false
                if (completion === updateCompletion) return true
            }
        }
    }

    /** Runs refreshes serially and completes only after the latest queued request. */
    private fun processUpdates(completion: CountDownLatch) {
        try {
            while (true) {
                val request = synchronized(this) {
                    if (isClosed) {
                        pendingUpdate = null
                        isUpdating = false
                        isRebuildingMissingProjectInfo = false
                        completion.countDown()
                        return@synchronized null
                    }
                    pendingUpdate.also {
                        pendingUpdate = null
                        if (it == null) {
                            isUpdating = false
                            isRebuildingMissingProjectInfo = false
                            completion.countDown()
                        }
                    }
                } ?: return
                update(request.first, request.second)
            }
        } finally {
            if (completion.count > 0) {
                finishUpdates(completion)
            }
        }
    }

    @Synchronized
    private fun finishUpdates(completion: CountDownLatch) {
        if (updateCompletion === completion) {
            isUpdating = false
            isRebuildingMissingProjectInfo = false
            pendingUpdate = null
        }
        completion.countDown()
    }

    private fun update(specificCompileCommand: String?, buildTarget: BuildTarget): Boolean {
        try {
            GradleScriptWriter(pathManager, logger).writeInitGradleFile()
            compileContextManager.ensureInitProjectInfoIfAvailable()

            // cannot use --dry-run only on Gradle 8.x, it cannot get kotlin task
            // use real command to detect build variant correctly
            var finalCompileCommand = if (specificCompileCommand.isNullOrEmpty()) {
                val baseBuildCommand = deployHistoryManager.getFullBuildInfo()?.compileCommand
                if (baseBuildCommand == null) {
                    logger.debug("cannot get standard base build command, can not update")
                    return false
                }
                baseBuildCommand
            } else {
                specificCompileCommand
            }
            if (!CompileProjectCommand.isNormalGradleCommand(finalCompileCommand)) {
                logger.debug("finalCompileCommand: $finalCompileCommand is not normal gradle command, can not update")
                return false
            }

            // e.g. ./gradlew assembleDebug --dry-run --console=plain --no-daemon -Dorg.gradle.configuration-cache.problems=warn
            // -I /build/jugg/readProjectInfo.gradle.kts -Pjugg.inject.application.enable=true
            if (!finalCompileCommand.contains("--dry-run")) {
                finalCompileCommand += " --dry-run"
            }
            if (!finalCompileCommand.contains("--no-daemon")) {
                finalCompileCommand += " --no-daemon"
            }

            val compileEnv = compileEnvironmentSource.buildCompileEnv(logger)
            val localFetchCommand = CompileProjectCommand(
                finalCompileCommand,
                pathManager.projectDir.path,
                pathManager.initGradleFilePath.path,
                logger = logger,
                buildTarget = buildTarget,
                compileEnv = compileEnv,
            )
            synchronized(this) {
                if (isClosed) {
                    return false
                }
                cmdExecutor.prepareForInvoke()
            }
            logger.debug("runUpdateIfNeeded start")
            TimeLogger.start("localFetch")
            dependencyChangeManager.onStartSyncing(isFromIde = false)
            val result = cmdExecutor.invoke(localFetchCommand, compileEnv)
            TimeLogger.end("localFetch", logger)
            logger.debug("runUpdateIfNeeded end, result: $result")

            val isSuccess = result == 0
            if (isSuccess) {
                // update success
                markIsNeedUpdate(false)
                compileContextManager.updateCompileContextAfterLocalFetch(buildTarget)
            }
            dependencyChangeManager.onEndSyncing(isFromIde = false, isSuccess, compileContextManager.compileContext)
            return isSuccess
        } catch (e: Exception) {
            logger.warn("runUpdateIfNeeded exception", e)
            return false
        }
    }

    private fun Long.timeStampToTime(): String {
        return SimpleDateFormat("MM-dd HH:mm:ss.SSS").format(Date(this))
    }

    override fun close() {
        val completion = synchronized(this) {
            if (isClosed) return
            isClosed = true
            isNeedWaitAfterRemoteCompile = false
            isUpdating = false
            isRebuildingMissingProjectInfo = false
            pendingUpdate = null
            updateCompletion
        }
        completion.countDown()
        cmdExecutor.release()
    }
}
