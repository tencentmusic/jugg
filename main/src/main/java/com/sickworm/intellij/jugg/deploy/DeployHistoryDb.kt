package com.sickworm.intellij.jugg.deploy

import com.google.gson.Gson
import com.google.gson.GsonBuilder
import com.intellij.openapi.diagnostic.Logger
import com.sickworm.intellij.jugg.compiler.CompileFile
import com.sickworm.intellij.jugg.compiler.clearDir
import com.sickworm.intellij.jugg.git.FileMatcher
import com.sickworm.intellij.jugg.git.GitManager
import com.sickworm.intellij.jugg.git.IFileMatcher
import com.sickworm.intellij.jugg.project.info.ModuleInfo
import com.sickworm.intellij.jugg.git.IGitManager
import com.sickworm.intellij.jugg.gradle.compile.isChild
import com.sickworm.intellij.jugg.platform.PlatformApi
import com.sickworm.intellij.jugg.project.change.ChangedFile
import com.sickworm.intellij.jugg.project.change.IFileChangesHandler
import java.io.File
import java.security.MessageDigest

/**
 * Record deploy history, persist records for recovery the next time the project is opened.
 */
class DeployHistoryDb(
    private val projectDir: File,
    dbDir: File,
    private val fileChangesHandler: IFileChangesHandler,
    private val logger: Logger,
) {

    companion object {
        private const val CRC_DIAGNOSTIC_SAMPLE_LIMIT = 8
    }

    /** File to store deploy history */
    private val deployHistoryFile = File(dbDir, "deploy_history.json")

    /** File to store deploy history */
    private val overlayIdsFile = File(dbDir, "overlay_ids.json")

    /** Directory to store deploy items */
    private val deployItemsDir = File(dbDir, "deploys")

    /** Directory to store deployment changes record */
    private val deployLogsDir = File(dbDir, "logs")

    /** Directory to store build files, use to show diff in the future */
    private val buildFilesDir = File(dbDir, "build_files")
    private val tempBuildFilesDir = File(dbDir, ".build_files_tmp")
    /** Relative paths imported from a cache snapshot that must be recompiled even if source CRC matches deployed history. */
    private val forcedRecompilePathsFile = File(dbDir, "forced_recompile_paths.json")

    private val gitManager: IGitManager = GitManager.createGitManagerAndTrySearchParent(projectDir)
    private val crcCache = FileCrcCache(File(dbDir, "crc_cache.json"), logger)

    private val isRootGitAvailable: Boolean
        get() = gitManager.hasInitGit && (gitManager.getLastCommitHash() != null)

    private fun currentRootGitBranch(): String? =
        if (isRootGitAvailable) (gitManager as? GitManager)?.getCurrentBranchName() else null

    val isAvailable: Boolean
        get() = isRootGitAvailable || hasAvailableSubmoduleGitHistory()

    private fun hasAvailableSubmoduleGitHistory(): Boolean {
        val subCommits = DeployHistoryData.load(deployHistoryFile)
            ?.subModulesFullCompileGitCommitHash
            ?.filterValues { it != null }
            ?: return false
        if (subCommits.isEmpty()) {
            return false
        }
        // Only check .git presence here to avoid opening all JGit repos on frequent status reads.
        return subCommits.keys.any { rootDir ->
            GitManager.createGitManagerAndTrySearchParent(File(rootDir)).hasInitGit
        }
    }

    @Suppress("UNCHECKED_CAST")
    var overlayIds: Map<String, String>
        get() {
            if (!overlayIdsFile.exists()) {
                return emptyMap()
            }
            val json = overlayIdsFile.readText()
            val map = Gson().fromJson(json, Map::class.java)
            return try {
                map as Map<String, String>
            } catch (e: Exception) {
                logger.warn("Failed to parse overlay ids from file: $json")
                emptyMap()
            }
        }
        set(value) {
            val gson = GsonBuilder().setPrettyPrinting().create()
            val string = gson.toJson(value)
            overlayIdsFile.parentFile?.mkdirs()
            overlayIdsFile.writeText(string)
        }

    fun getChangedFilesSinceLastFullCompiled(isOnInit: Boolean): List<File>? {
        logger.debug("getChangedFilesSinceLastFullCompiled isOnInit $isOnInit")
        if (!isAvailable) {
            logger.info("Git not init in this project.")
            if (isOnInit) {
                deleteHistory()
            }
            return null
        }

        val deployHistoryData = DeployHistoryData.load(deployHistoryFile)
        if (deployHistoryData == null || !deployHistoryData.hasValidGitHistory) {
            logger.info("Project has not been commit yet, no valid git commit in deploy history, need full compile first.")
            if (isOnInit) {
                deleteHistory()
            }
            return null
        }
        val dirAndCommitMap = deployHistoryData.toGitCommitMap()

        val changedFiles = mutableMapOf<String, File>()
        deployHistoryData.changedFiles?.keys?.forEach { path ->
            val file = File(projectDir, path).absoluteFile.normalize()
            changedFiles[file.path] = file
        }
        dirAndCommitMap.forEach { (rootDir, commit) ->
            val subChangedFiles = getGitChangedFiles(rootDir, commit, isOnInit)
            logger.debug("getChangedFilesSinceLastFullCompiled, dir: ${rootDir}, files: ${subChangedFiles?.map { it.name }}")
            if (subChangedFiles == null) {
                logger.warn("getChangedFilesSinceLastFullCompiled failed")
                return null
            }
            subChangedFiles.forEach { file ->
                val normalizedFile = file.absoluteFile.normalize()
                changedFiles[normalizedFile.path] = normalizedFile
            }
        }
        val forcedRelativePaths = getForcedRecompilePaths()
        val forcedNormalizedPaths = mutableSetOf<String>()
        forcedRelativePaths.forEach { relPath ->
            val file = File(projectDir, relPath).absoluteFile.normalize()
            forcedNormalizedPaths.add(file.path)
            changedFiles[file.path] = file
        }
        val candidates = changedFiles.values
        val undeployFiles = candidates.filter {
            if (!it.exists()) {
                return@filter false
            }
            if (it.path in forcedNormalizedPaths) {
                return@filter true
            }
            isCrcChanged(deployHistoryData, it)
        }
        logCrcDiagnostic(deployHistoryData, candidates, undeployFiles)
        if (crcCache.isDirty) {
            pruneAndSaveCrcCache(deployHistoryData)
        }
        logger.debug("getChangedFilesSinceLastFullCompiled, final files: ${undeployFiles.map { it.name }}")
        return undeployFiles
    }

    private fun logCrcDiagnostic(
        deployHistoryData: DeployHistoryData,
        candidates: Collection<File>,
        selectedFiles: List<File>,
    ) {
        val missingCount = candidates.count { !it.exists() }
        val unrecordedCount = selectedFiles.count {
            deployHistoryData.changedFiles?.get(it.relativeTo(projectDir).path) == null
        }
        val crcChangedCount = selectedFiles.size - unrecordedCount
        val crcMatchedCount = candidates.size - missingCount - selectedFiles.size
        val selectedSamples = selectedFiles.take(CRC_DIAGNOSTIC_SAMPLE_LIMIT).map { file ->
            val path = file.relativeTo(projectDir).path
            val storedCrc = deployHistoryData.changedFiles?.get(path)
            if (storedCrc == null) "$path(no-record)" else "$path($storedCrc->${file.cachedCrc32()})"
        }
        logger.debug("Git recovery CRC summary: candidates=${candidates.size}, selected=${selectedFiles.size}, " +
                    "missing=$missingCount, unrecorded=$unrecordedCount, crcChanged=$crcChangedCount, " +
                    "crcMatched=$crcMatchedCount, selectedSamples=$selectedSamples")
    }

    private fun getGitChangedFiles(rootDir: File, lastDeployCommitHash: String?, isOnInit: Boolean): List<File>? {
        if (lastDeployCommitHash == null) {
            logger.warn("${rootDir.absolutePath} has no full compile on specific commit, maybe Git is init after full compilation.")
            if (isOnInit) {
                deleteHistory()
            }
            return null
        }

        val lastProjectCommitHash = GitManager.createGitManagerAndTrySearchParent(rootDir).getLastCommitHash()
        if (lastProjectCommitHash == null) {
            logger.warn("${rootDir.absolutePath} has no git commit, maybe Git is delete after full compilation.")
            if (isOnInit) {
                deleteHistory()
            }
            return null
        }

        val gitManager = GitManager.createGitManagerAndTrySearchParent(rootDir)
        val gitChangedStart = System.currentTimeMillis()
        val changedSinceLastDeployFiles = try {
            gitManager.getChangedFiles(lastDeployCommitHash, lastProjectCommitHash)
        } catch (e: Exception) {
            val fallback = if (isOnInit) "clearing history" else "skip runtime Git refresh"
            logger.warn("Saved commit ${lastDeployCommitHash.take(8)} is missing in ${rootDir.name}, " +
                    "$fallback. ${e.message}")
            if (isOnInit) {
                deleteHistory()
            }
            return null
        }
        logger.trace("[PERF] gitManager.getChangedFiles for ${rootDir.name}, cost=${System.currentTimeMillis() - gitChangedStart}ms, thread=${Thread.currentThread().name}")
        val uncommittedStart = System.currentTimeMillis()
        val uncommittedFiles = gitManager.getUncommittedFiles()
        logger.trace("[PERF] gitManager.getUncommittedFiles for ${rootDir.name}, cost=${System.currentTimeMillis() - uncommittedStart}ms, thread=${Thread.currentThread().name}")
        return changedSinceLastDeployFiles + uncommittedFiles
    }

    private fun isCrcChanged(deployHistoryData: DeployHistoryData, file: File): Boolean {
        val path = file.relativeTo(projectDir).path
        val fileCrc = deployHistoryData.changedFiles?.get(path)

        val isOnUncommittedFileList = fileCrc != null
        if (!isOnUncommittedFileList) {
            // not in uncommitted file list
            return true
        }

        val newCrc = file.cachedCrc32()
        if (fileCrc != newCrc) {
            // file changed
            return true
        }
        return false
    }

    fun deleteHistory() {
        deployHistoryFile.delete()
        DeployHistoryData.invalidateCache(deployHistoryFile)
        forcedRecompilePathsFile.delete()
        ownsPendingCompileLog = false
        deployLogsDir.deleteRecursively()
        deployItemsDir.deleteRecursively()
    }

    fun beforeFullCompiled(changedFiles: List<ChangedFile>) {
        logger.debug("beforeFullCompiled, changed files: ${changedFiles.map { it.file }}")
        stashBuildFiles(changedFiles)
    }

    private fun stashBuildFiles(changedFiles: List<ChangedFile>, isUpdateWhenMissing: Boolean = false) {
        // save build files on beforeFullCompiled to avoid build file change during full compilation
        val relativeBuildFiles = changedFiles.filter {
            val isBuildFile = it.type == CompileFile.Type.BuildFile || it.type == CompileFile.Type.AndroidManifest
            if (!isBuildFile) {
                return@filter false
            }
            if (!it.file.exists()) {
                logger.debug("stashBuildFiles, file not exist: ${it.file}")
                return@filter false
            }
            return@filter true
        }.map {
            it.file
        }

        if (!isUpdateWhenMissing) {
            tempBuildFilesDir.clearDir()
            tempBuildFilesDir.mkdirs()
        }
        relativeBuildFiles.forEach {
            // path may not in the projectDir, so we cannot store it by relative path
            // store the path by file name
            val destFile = File(tempBuildFilesDir, it.pathKey)
            if (isUpdateWhenMissing) {
                if (!destFile.exists()) {
                    logger.debug("stashBuildFiles, copy build file $it -> $destFile")
                    it.copyTo(destFile)
                }
            } else {
                logger.debug("stashBuildFiles, copy build file $it -> $destFile")
                it.copyTo(destFile, overwrite = true)
            }
        }
    }

    private fun commitBuildFiles() {
        buildFilesDir.mkdirs()
        tempBuildFilesDir.listFiles()?.forEach {
            val buildFile = File(buildFilesDir, it.name)
            it.renameTo(buildFile)
            logger.debug("commitBuildFiles, commit file: $it -> $buildFile")
        }
        tempBuildFilesDir.deleteRecursively()
    }

    fun resetHistoryAfterFullCompiled(modules: Map<String, ModuleInfo>, startCompileTime: Long) {
        logger.debug("resetHistoryAfterFullCompiled")
        deleteHistory()

        val newDeployHistoryData: DeployHistoryData = try {
            createDeployHistoryData(modules, startCompileTime)
        } catch (e: Exception) {
            logger.debug("createDeployHistoryData failed ", e)
            logger.warn("CreateDeployHistoryData failed, won't enable deploy history.")
            DeployHistoryData(null, null, 0, emptyMap())
        }
        newDeployHistoryData.save(deployHistoryFile)
        if (newDeployHistoryData.hasValidGitHistory) {
            pruneAndSaveCrcCache(newDeployHistoryData)
        }
        updateBuildFilesAfterFullBuild(newDeployHistoryData)

        logger.debug("resetHistoryAfterFullCompiled newDeployHistoryData: $newDeployHistoryData")
    }

    private fun createDeployHistoryData(modules: Map<String, ModuleInfo>, startCompileTime: Long): DeployHistoryData {
        val rootGitAvailable = isRootGitAvailable
        val submoduleGitManagers = getSubmoduleGitManagers(modules.values, rootGitAvailable)
        if (!rootGitAvailable && submoduleGitManagers.isEmpty()) {
            logger.debug("createDeployHistoryData git not available")
            return DeployHistoryData(null, null, 0, emptyMap())
        }

        val changedFiles = mutableMapOf<String, Long>()
        val newCommitHash = if (rootGitAvailable) {
            // add changed files in project root
            logger.debug("resetHistoryAfterFullCompiled, getUncommittedFiles from: ${gitManager.rootDir}")
            val mainChangedFiles = gitManager.getUncommittedFiles()
                .filter { it.exists() } // ignore deleted files
                .associate { it.toChangedFilePair(startCompileTime) }
            changedFiles.putAll(mainChangedFiles)
            gitManager.getLastCommitHash()
        } else {
            null
        }

        // add changed files in submodules
        val subModuleChangedFiles = submoduleGitManagers.values.map { submoduleGitManager ->
            logger.debug("resetHistoryAfterFullCompiled, getUncommittedFiles from submodule: ${submoduleGitManager.rootDir}")
            submoduleGitManager.getUncommittedFiles()
                .filter { it.exists() } // ignore deleted files
                .associate { it.toChangedFilePair(startCompileTime) }
        }
        subModuleChangedFiles.forEach {
            changedFiles.putAll(it)
        }
        // get map of <submodule, commit>
        val subModulesFullCompileGitCommitHash = submoduleGitManagers.mapValues { (_, submoduleGitManager) ->
            submoduleGitManager.getLastCommitHash()
        }

        return DeployHistoryData(
            fullCompileGitCommitHash = newCommitHash,
            subModulesFullCompileGitCommitHash = subModulesFullCompileGitCommitHash,
            incDeployTimes = 0,
            changedFiles = changedFiles,
            gitBranch = currentRootGitBranch(),
        )
    }

    private fun updateBuildFilesAfterFullBuild(newDeployHistoryData: DeployHistoryData) {
        val allChangedFileRelativePaths = newDeployHistoryData.changedFiles?.keys ?: emptyList()
        val allChangedFiles = allChangedFileRelativePaths.map {
            File(projectDir, it)
        }
        val allChangedBuildFiles = fileChangesHandler
            .filter(allChangedFiles)
            .filter { it.type == CompileFile.Type.BuildFile || it.type == CompileFile.Type.AndroidManifest }
        logger.debug("checkBuildFilesAfterFullBuild allChangedBuildFiles: ${allChangedBuildFiles.map { it.file }}")

        // ensure all build files are saved into buildFilesDir
        stashBuildFiles(allChangedBuildFiles, isUpdateWhenMissing = true)
        buildFilesDir.clearDir()
        buildFilesDir.mkdirs()
        commitBuildFiles()
    }

    private fun getSubmoduleGitManagers(
        modules: Collection<ModuleInfo>,
        rootGitAvailable: Boolean,
    ): Map<String, IGitManager> {
        val subModulesGitManager = mutableMapOf<String, IGitManager>()
        val existGitRoots = mutableSetOf<String>()
        if (rootGitAvailable) {
            existGitRoots.add(gitManager.rootDir.absolutePath)
        }
        modules.forEach {
            val subModuleGitManager = GitManager.createGitManagerAndTrySearchParent(it.moduleRootDir)
            if (!subModuleGitManager.hasInitGit || subModuleGitManager.getLastCommitHash() == null) {
                logger.debug("getSubmoduleGitManagers, skip module without valid git repo: ${it.moduleRootDir}")
                return@forEach
            }
            if (subModuleGitManager.rootDir.absolutePath !in existGitRoots) {
                existGitRoots.add(subModuleGitManager.rootDir.absolutePath)
                subModulesGitManager[subModuleGitManager.rootDir.absolutePath] = subModuleGitManager
            }
        }
        return subModulesGitManager
    }

    // A later round can overwrite the diagnostic log without accounting for earlier classpath writes.
    var ownsPendingCompileLog = false
        private set

    private var nextIncDeployHistoryData = DeployHistoryData(null, null, 0, emptyMap())

    fun beforeIncrementalCompile(sourceFiles: List<ChangedFile>) {
        logger.debug("beforeIncrementalCompile, sourceFiles: ${sourceFiles.map { it.file }}")
        val newDeployedFiles = sourceFiles.associate {
            it.file.toChangedFilePair()
        }

        val deployHistoryData = DeployHistoryData.load(deployHistoryFile)
        if (deployHistoryData == null) {
            logger.info("Project has no deployment history.")
            return
        }

        nextIncDeployHistoryData = deployHistoryData.copy(
            changedFiles = (deployHistoryData.changedFiles ?: emptyMap()) + newDeployedFiles,
            incDeployTimes = deployHistoryData.incDeployTimes + 1,
            gitBranch = currentRootGitBranch(),
        )

        // print log file
        val tempLogFile = nextIncDeployHistoryData.getDeployLogFile(true)
        if (!tempLogFile.exists()) ownsPendingCompileLog = true
        tempLogFile.parentFile?.mkdirs()
        tempLogFile.writeText(sourceFiles.joinToString("\n") {
            it.toString()
        })
        stashBuildFiles(sourceFiles)
    }

    fun updateHistoryAfterIncrementalCompile() {
        logger.debug("updateHistoryAfterIncrementalCompile")
        ownsPendingCompileLog = false
        nextIncDeployHistoryData.save(deployHistoryFile)
        if (nextIncDeployHistoryData.hasValidGitHistory) {
            pruneAndSaveCrcCache(nextIncDeployHistoryData)
        }

        val tempLogFile = nextIncDeployHistoryData.getDeployLogFile(true)
        val logFile = nextIncDeployHistoryData.getDeployLogFile(false)
        if (tempLogFile.exists()) {
            logFile.delete()
            tempLogFile.renameTo(logFile)
        }
        forcedRecompilePathsFile.delete()
        commitBuildFiles()
    }

    private fun DeployHistoryData.getDeployLogFile(isTemp: Boolean): File {
        val fileName =
            if (isTemp) ".deploy_${incDeployTimes}.log.tmp"
            else "deploy_${incDeployTimes}.log"
        return File(deployLogsDir, fileName)
    }

    fun filterUnchangedFiles(files: List<File>): List<File> {
        if (!isAvailable) {
            logger.debug("filterUnchangedFiles failed, Git not init in this project.")
            return emptyList()
        }

        val deployHistoryData = DeployHistoryData.load(deployHistoryFile) ?: run {
            logger.debug("filterUnchangedFiles failed, Project has no deployment history.")
            return emptyList()
        }

        val gitCommitMap = deployHistoryData.toGitCommitMap()
        if (gitCommitMap.isEmpty()) {
            logger.debug("filterUnchangedFiles failed, Project has no full compile history.")
            return emptyList()
        }
        val gitFileMap = gitCommitMap.keys.associateWith { mutableListOf<File>() }

        logger.debug("filterUnchangedFiles filtering ${files.map { it.name }} in ${gitFileMap.map { it.key.path }}")
        val forcedNormalizedPaths = getForcedRecompilePaths()
            .map { File(projectDir, it).absoluteFile.normalize().path }
            .toSet()
        val unchangedFiles = mutableListOf<File>()
        files.forEach { file ->
            if (file.absoluteFile.normalize().path in forcedNormalizedPaths) {
                return@forEach
            }
            val path = file.relativeTo(projectDir).path
            val fileCrc = deployHistoryData.changedFiles?.get(path)

            val isOnUncommittedFileList = fileCrc != null
            if (isOnUncommittedFileList) {
                val newCrc = file.cachedCrc32()
                if (fileCrc != newCrc) {
                    // file changed, don't put it in gitFileMap
                    return@forEach
                } else {
                    // file not changed
                    unchangedFiles.add(file)
                    return@forEach
                }
            }


            // file not in records, use git to check it later
            val gitRootDir = file.findClosestParent(gitFileMap.keys)
            if (gitRootDir != null) {
                gitFileMap[gitRootDir]?.add(file)
            }
        }

        gitFileMap.forEach { (projectDir, files) ->
            if (files.isEmpty()) {
                logger.debug("filterUnchangedFiles filtering [] in $projectDir")
                return@forEach
            }

            val gitManager = GitManager.createGitManagerAndTrySearchParent(projectDir)
            logger.debug("filterUnchangedFiles filtering ${files.map { it.name }} in ${gitManager.rootDir}")
            val changedFileByGit = gitManager.filterChangedFiles(gitCommitMap[projectDir]!!, files).map {
                it.absolutePath
            }.toSet()
            files.forEach {
                if (it.absolutePath !in changedFileByGit) {
                    unchangedFiles.add(it)
                }
            }
        }

        unchangedFiles.removeIf {
            // ignored files will be listed in unchangedFiles.
            // if it is force to detect changes, remove them here.
            if (dontFilterIgnoreFileMatcher.isMatch(it)) {
                logger.debug("File $it is in don't filter file matcher list, skip it.")
                return@removeIf true
            }
            return@removeIf false
        }

        logger.debug("filterUnchangedFiles result: ${unchangedFiles.map { it.name }}")

        return unchangedFiles
    }

    private fun File.toChangedFilePair(startCompileTime: Long = Long.MAX_VALUE): Pair<String, Long> {
        val relativePath = relativeTo(projectDir).path
        val crc = if (lastModified() <= startCompileTime) {
            cachedCrc32()
        } else {
            // mark file as dirty by set crc32 to 0 if file is modified after startCompileTime
            logger.debug("File $relativePath is modified after startCompileTime, mark it as dirty.")
            0L
        }
        return relativePath to crc
    }

    private fun File.cachedCrc32(): Long {
        return crcCache.getCrc32(this)
    }

    private fun pruneAndSaveCrcCache(deployHistoryData: DeployHistoryData) {
        val activePaths = deployHistoryData.changedFiles?.keys.orEmpty()
            .map { File(projectDir, it).absoluteFile.normalize().path }
            .toSet()
        crcCache.pruneAndSave(activePaths)
    }

    fun getLastBuildFiles(files: List<ChangedFile>): List<Pair<ChangedFile, File?>> {
        val deployHistoryData = DeployHistoryData.load(deployHistoryFile) ?: return files.map { it to null }

        val remainFiles = files.toMutableList()
        val result = mutableListOf<Pair<ChangedFile, File?>>()

        // find it in build dir first. some build files may not be commited, instead they are in buildFilesDir
        files.forEach { file ->
            val lastBuildFile = File(buildFilesDir, file.file.pathKey)
            if (lastBuildFile.exists()) {
                result.add(file to lastBuildFile)
                remainFiles.remove(file)
            }
        }

        val gitDirToHashMap = deployHistoryData.toGitCommitMap()

        remainFiles.forEach { file ->
            var lastBuildCommitId: String? = null
            val rootDir = file.file.findClosestParent(gitDirToHashMap.keys)
            if (rootDir != null) {
                lastBuildCommitId = gitDirToHashMap[rootDir]
            }

            if (lastBuildCommitId == null || rootDir == null) {
                logger.debug("getLastBuildFile for $file, lastBuildCommitId is null, which should not happen.")
                result.add(file to null)
                return@forEach
            }

            val lastBuildFile = File(buildFilesDir, file.file.pathKey)
            logger.debug("getLastBuildFile, $lastBuildFile exists: ${lastBuildFile.exists()}")
            if (!lastBuildFile.exists()) {
                val isSuccess = GitManager.createGitManagerAndTrySearchParent(rootDir)
                    .getLastCommitFileContent(lastBuildCommitId, file.file, lastBuildFile)
                logger.debug("getLastBuildFile, getLastCommitFileContent exists: $isSuccess")
            }

            if (lastBuildFile.exists()) {
                result.add(file to lastBuildFile)
            } else {
                result.add(file to null)
            }
        }

        return result
    }

    fun getDeployHistoryData(): DeployHistoryData? {
        return DeployHistoryData.load(deployHistoryFile)
    }

    /** Reads deploy history strictly from disk without mutating files or reusing stale in-memory cache. */
    fun readDeployHistoryDataReadOnly(): DeployHistoryData? {
        return DeployHistoryData.load(deployHistoryFile, isUseCache = false)
    }

    /** Invalidates the in-process static cache entry for this project's deploy history file. */
    fun invalidateCache() {
        ownsPendingCompileLog = false
        DeployHistoryData.invalidateCache(deployHistoryFile)
    }

    /** Returns persisted project-relative paths that must be recompiled after a snapshot copy or restore. */
    fun getForcedRecompilePaths(): Set<String> {
        if (!forcedRecompilePathsFile.isFile) return emptySet()
        return try {
            val parsed = Gson().fromJson(forcedRecompilePathsFile.readText(Charsets.UTF_8), List::class.java)
            parsed?.mapNotNull { (it as? String)?.trim()?.takeIf(String::isNotEmpty) }?.toSet() ?: emptySet()
        } catch (e: Exception) {
            logger.debug("Failed to read forced recompile paths from ${forcedRecompilePathsFile.path}", e)
            emptySet()
        }
    }

    /** Persists or clears project-relative paths that must be recompiled after a snapshot copy or restore. */
    fun setForcedRecompilePaths(relativePaths: Collection<String>) {
        val normalized = relativePaths.map { it.replace('\\', '/').trim() }.filter { it.isNotEmpty() }.distinct().sorted()
        if (normalized.isEmpty()) {
            forcedRecompilePathsFile.delete()
            return
        }
        forcedRecompilePathsFile.parentFile?.mkdirs()
        forcedRecompilePathsFile.writeText(GsonBuilder().setPrettyPrinting().create().toJson(normalized), Charsets.UTF_8)
    }

    /** Lists temporary incremental compile log files written before a deployment commits. */
    fun findPendingIncrementalCompileLogFiles(): List<File> {
        if (!deployLogsDir.isDirectory) return emptyList()
        return deployLogsDir.listFiles()
            ?.filter { it.isFile && it.name.startsWith(".deploy_") && it.name.endsWith(".log.tmp") }
            ?.sortedBy { it.lastModified() }
            .orEmpty()
    }

    private var dontFilterIgnoreFileMatcher: IFileMatcher = FileMatcher()

    fun updateDontFilterIgnoredFileRules(projectDir: File, rules: List<String>) {
        dontFilterIgnoreFileMatcher.init(projectDir, rules)
    }

    private fun DeployHistoryData.toGitCommitMap(): Map<File, String> {
        val map = linkedMapOf<File, String>()
        if (fullCompileGitCommitHash != null) {
            map[projectDir] = fullCompileGitCommitHash
        }
        subModulesFullCompileGitCommitHash?.forEach { (rootDir, commitHash) ->
            if (commitHash != null) {
                map[File(rootDir)] = commitHash
            }
        }
        return map
    }

    private fun File.findClosestParent(directories: Collection<File>): File? {
        val parentDirectories = directories.filter { isChild(it) }
        return parentDirectories.maxByOrNull { it.absolutePath.length } // find the longest path
    }

    private val File.pathKey: String
            get() {
                val relativePath = relativeTo(projectDir).path
                return StringBuilder()
                    .append(relativePath.md5.substring(0, 8))
                    .append("_")
                    .append(relativePath.replace(File.separator, "_"))
                    .toString()
            }

    private val String.md5: String get() = MessageDigest.getInstance("MD5").digest(this.toByteArray()).toHex()
    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }
}

/**
 * Persisted deploy history.
 * Used to find out changed files since last deploy, even IDE is closed (requires Git).
 */
data class DeployHistoryData(
    val fullCompileGitCommitHash: String?,
    /** dir -> commit */
    val subModulesFullCompileGitCommitHash: Map<String, String?>?,
    val incDeployTimes: Int,
    /**
     * Map of RelativeFilePath to Crc32Hash.
     * Records changed files on full compile and deploy.
     */
    val changedFiles: Map<String, Long>?,
    val version: Int = LATEST_VERSION,
    /** Root Git branch active when this history entry was recorded, or null for detached HEAD / non-root Git / legacy v2 files. */
    val gitBranch: String? = null,
) {

    val hasValidGitHistory: Boolean
        get() = fullCompileGitCommitHash != null ||
            subModulesFullCompileGitCommitHash?.values?.any { it != null } == true

    fun save(target: File) {
        val gson = GsonBuilder().setPrettyPrinting().create()
        val string = gson.toJson(this)
        target.parentFile?.mkdirs()
        target.writeText(string)
        cache[target.absolutePath] = this
    }

    companion object {

        private const val LATEST_VERSION = 2

        private val cache = java.util.concurrent.ConcurrentHashMap<String, DeployHistoryData>()

        fun invalidateCache(target: File) {
            cache.remove(target.absolutePath)
        }

        fun load(target: File, isUseCache: Boolean = true): DeployHistoryData? {
            if (!target.exists()) {
                return null
            }

            val cacheKey = target.absolutePath
            if (isUseCache && cache.containsKey(cacheKey)) {
                return cache[cacheKey]
            }

            try {
                val json = target.readText()
                val data = Gson().fromJson(json, DeployHistoryData::class.java)
                if (data == null || data.version != LATEST_VERSION) {
                    return null
                }
                if (isUseCache) {
                    cache[cacheKey] = data
                }
                return data
            } catch (e: Exception) {
                return null
            }
        }
    }
}
