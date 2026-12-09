package com.sickworm.intellij.jugg.loader

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.diagnostic.Logger
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.ProjectManager
import com.sickworm.intellij.jugg.ide.SyncEvent
import com.sickworm.intellij.jugg.ide.IJuggManagerCaller
import com.sickworm.intellij.jugg.ai.mcp.McpLocalServer
import com.sickworm.intellij.jugg.project.runtime.ProjectDirNormalizer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.io.File
import com.sickworm.intellij.jugg.project.runtime.JuggProcessLease

object JuggInitializer {

    private var processLease: JuggProcessLease? = null

    private val instanceSet = mutableMapOf<String, JuggLoader>()

    private val logger = Logger.getInstance("JuggInitializer")


    @Synchronized
    fun onSyncEvent(project: Project, syncEvent: SyncEvent) {
        val instance = instanceSet[project.basePath]
        instance?.juggManager?.onSyncEvent(syncEvent)
    }

    @Synchronized
    fun init(project: Project) {
        val projectDir: String? = project.basePath
        if (projectDir == null || !File(projectDir).exists()) {
            logger.error("Can not get Jugg project dir, exit")
            return
        }

        if (instanceSet.containsKey(projectDir)) {
            logger.debug("Jugg already init on ${projectDir}, exit init")
            return
        }

        if (processLease == null) {
            processLease = JuggProcessLease.acquire("idea")
            Runtime.getRuntime().addShutdownHook(Thread({ processLease?.close() }, "jugg-process-lease"))
        }
        val instance = JuggLoader(project, File(projectDir))
        instanceSet[projectDir] = instance
        instance.init()

        try {
            McpLocalServer.start()
        } catch (e: IllegalArgumentException) {
            logger.warn("Failed to start MCP Local Server due to invalid port configuration", e)
        }
    }

    @Synchronized
    fun release(project: Project) {
        val instance = instanceSet.remove(project.bashPathOrDefault)
        instance?.release()

        if (instanceSet.isEmpty()) {
            McpLocalServer.stop()
        }
    }

    @Synchronized
    fun reopenAllProjectsAsync() {
        CoroutineScope(Dispatchers.IO).launch {
            ApplicationManager.getApplication().invokeAndWait {
                try {
                    val projects = instanceSet.values.map { it.project }
                    projects.forEach {
                        ProjectManager.getInstance().reloadProject(it)
                    }
                } catch (e: Exception) {
                    logger.error("Failed to release Jugg project dirs: ", e)
                }
            }
        }
    }

    fun getManager(project: Project?): IJuggManagerCaller? {
        if (project == null) {
            return null
        }
        return instanceSet[project.bashPathOrDefault]?.juggManager
    }

    fun getManager(projectDir: String): IJuggManagerCaller? {
        val normalizedProjectDir = ProjectDirNormalizer.normalizeProjectDir(projectDir)
        return instanceSet.entries.firstOrNull { (key, _) ->
            ProjectDirNormalizer.projectDirEquals(key, normalizedProjectDir)
        }?.value?.juggManager
    }

    @Synchronized
    fun getInitializedProjectDirs(): List<String> {
        return instanceSet.keys.toList().sorted()
    }

    private val Project.bashPathOrDefault get() = basePath ?: "null"
}
