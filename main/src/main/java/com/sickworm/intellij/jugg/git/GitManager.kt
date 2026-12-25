package com.sickworm.intellij.jugg.git

import org.eclipse.jgit.api.Git
import org.eclipse.jgit.api.Status
import org.eclipse.jgit.api.errors.JGitInternalException
import org.eclipse.jgit.api.errors.NoHeadException
import org.eclipse.jgit.errors.RepositoryNotFoundException
import org.eclipse.jgit.lib.IndexDiff
import org.eclipse.jgit.lib.Repository
import org.eclipse.jgit.lib.RepositoryBuilder
import org.eclipse.jgit.lib.ObjectId
import org.eclipse.jgit.lib.ObjectLoader
import org.eclipse.jgit.revwalk.RevCommit
import org.eclipse.jgit.revwalk.RevWalk
import org.eclipse.jgit.storage.file.FileBasedConfig
import org.eclipse.jgit.submodule.SubmoduleWalk
import org.eclipse.jgit.treewalk.AbstractTreeIterator
import org.eclipse.jgit.treewalk.CanonicalTreeParser
import org.eclipse.jgit.treewalk.FileTreeIterator
import org.eclipse.jgit.treewalk.TreeWalk
import org.eclipse.jgit.treewalk.filter.PathFilter
import org.eclipse.jgit.treewalk.filter.PathFilterGroup
import org.eclipse.jgit.util.FS
import java.io.File
import java.io.IOException
import java.nio.charset.Charset


/**
 * GitManager-backed repository service for change detection and commit-content queries.
 * Collaboration: Instantiated directly or through [createGitManagerAndTrySearchParent], and delegates worktree repository creation to [WorktreeRepositoryBuilder].
 * Data Contract: [rootDir] is the working root; APIs return safe fallbacks (null/false/empty) when repository state is unavailable.
 */
class GitManager (
    override val rootDir: File,
): IGitManagerEx {

    /**
     * typically:
     * isWorkTree=true -> .git/worktrees/xxx
     * isWorkTree=false -> .git
     *
     * read every time to read the newest structure
     */
    private val targetGitDir: File get() = getGitDir(rootDir)
    private val isWorkTree: Boolean get() = File(targetGitDir, "commondir").exists()

    private val gitDir: File get() = if (isWorkTree) {
        val rawCommonDir = File(targetGitDir, "commondir").readText(Charsets.UTF_8).trim()
        if (File(rawCommonDir).isAbsolute) File(rawCommonDir) else File(targetGitDir, rawCommonDir)
    } else {
        targetGitDir
    }

    /** Canonical common `.git` directory shared by the main working tree and all linked worktrees. */
    val commonGitDir: File get() = runCatching {
        canonicalOrNormalized(gitDir)
    }.getOrElse {
        File(rootDir, ".git").absoluteFile.normalize()
    }

    /**
     * Returns true only when [rootDir] is a linked Git worktree managed under `<commonGitDir>/worktrees/`.
     * Excludes regular repositories and Git submodules whose `.git` file points into `.git/modules/`.
     */
    val isLinkedWorktree: Boolean get() = runCatching {
        val dotGit = File(rootDir, ".git")
        if (!dotGit.isFile) return@runCatching false
        val target = canonicalOrNormalized(targetGitDir)
        val common = commonGitDir
        if (!File(target, "commondir").isFile || !File(target, "gitdir").isFile) return@runCatching false
        val worktreesDir = canonicalOrNormalized(File(common, "worktrees"))
        target.parentFile == worktreesDir
    }.getOrDefault(false)

    /**
     * Returns true when [rootDir] is a Google `repo` project checkout whose workspace references
     * another existing non-bare `repo` workspace containing the same project (via `[repo] reference`
     * in `.repo/manifests.git/config` or `objects/info/alternates`).
     */
    val isRepoReferenceWorktree: Boolean get() = runCatching {
        hasInitGit && resolveDirectRepoReferenceCheckouts().isNotEmpty()
    }.getOrDefault(false)

    /**
     * Resolves the canonical root directory of the main Git working tree for this repository:
     * - Returns `null` when Git is not initialized, or when [isLinkedWorktree] is true for a bare repository
     *   (or when the main working tree is absent on disk).
     * - Returns [rootDir] (canonical/normalized) when [isLinkedWorktree] is false, so standalone Google
     *   `repo --reference` workspaces keep their own independent root instead of merging into upstream `.repo`.
     * - Returns the main working tree root discovered from [commonGitDir] when [isLinkedWorktree] is true.
     */
    fun resolveMainWorktreeRootDir(): File? {
        if (!hasInitGit) return null
        if (!isLinkedWorktree) return canonicalOrNormalized(rootDir)
        val mainManager = resolveCommonMainWorktreeManager(commonGitDir) ?: return null
        return canonicalOrNormalized(mainManager.rootDir)
    }

    /**
     * Lists existing sibling checkouts (main working tree plus other linked worktrees sharing
     * [commonGitDir], plus referenced Google `repo` checkouts when applicable), excluding
     * [rootDir] itself and any bare or missing working trees.
     */
    fun listSiblingWorktrees(): List<GitWorktreeEntry> {
        if (!hasInitGit) return emptyList()
        val common = commonGitDir
        if (!common.isDirectory) return emptyList()
        val currentRoot = canonicalOrNormalized(rootDir)
        val siblings = LinkedHashMap<String, GitWorktreeEntry>()
        var commonMainManager: GitManager? = null

        val mainManager = resolveCommonMainWorktreeManager(common)
        if (mainManager != null) {
            val mainRoot = canonicalOrNormalized(mainManager.rootDir)
            if (mainRoot != currentRoot) {
                siblings[mainRoot.path] = GitWorktreeEntry(mainRoot, isMain = !mainManager.isRepoReferenceWorktree)
                commonMainManager = mainManager
            }
        }

        val worktreesDir = File(common, "worktrees")
        worktreesDir.listFiles()?.filter { it.isDirectory }?.sortedBy { it.name }?.forEach { entryDir ->
            runCatching {
                val gitdirFile = File(entryDir, "gitdir")
                if (!gitdirFile.isFile) return@runCatching
                val rawGitPath = gitdirFile.readText(Charsets.UTF_8).trim()
                    .takeIf { it.isNotEmpty() } ?: return@runCatching
                val dotGitFile = if (File(rawGitPath).isAbsolute) File(rawGitPath) else File(entryDir, rawGitPath)
                val wtRoot = dotGitFile.parentFile?.let(::canonicalOrNormalized) ?: return@runCatching
                if (!wtRoot.isDirectory || !File(wtRoot, ".git").exists() || wtRoot == currentRoot) return@runCatching
                if (wtRoot.path in siblings) return@runCatching
                val candidateManager = GitManager(wtRoot)
                if (!candidateManager.hasInitGit || candidateManager.commonGitDir != common) return@runCatching
                siblings[wtRoot.path] = GitWorktreeEntry(wtRoot, isMain = false)
            }
        }

        val repoRefSeed = if (resolveCurrentRepoProjectLayout() != null) this else commonMainManager
        repoRefSeed?.resolveRepoReferenceSiblings(excludedRoot = currentRoot)?.forEach { entry ->
            if (entry.rootDir.path !in siblings) {
                siblings[entry.rootDir.path] = entry
            }
        }

        return siblings.values.toList()
    }

    private fun resolveCommonMainWorktreeManager(common: File): GitManager? {
        if (!common.isDirectory || isBareRepository(common)) return null
        val mainRoot = if (common.name == ".git") {
            common.parentFile?.let(::canonicalOrNormalized)?.takeIf { it.isDirectory && File(it, ".git").isDirectory }
        } else {
            parseRepoProjectLayout(common)?.let { layout ->
                canonicalOrNormalized(File(layout.workspaceRoot, layout.projectRelPath))
                    .takeIf { it.isDirectory && File(it, ".git").exists() }
            }
        } ?: return null
        val mainManager = GitManager(mainRoot)
        return mainManager.takeIf { it.hasInitGit && it.commonGitDir == common }
    }

    private fun resolveCurrentRepoProjectLayout(): RepoProjectLayout? {
        if (isLinkedWorktree) return null
        val layout = parseRepoProjectLayout(canonicalOrNormalized(targetGitDir)) ?: return null
        val expectedRoot = canonicalOrNormalized(File(layout.workspaceRoot, layout.projectRelPath))
        return layout.takeIf { expectedRoot == canonicalOrNormalized(rootDir) }
    }

    private fun resolveRepoReferenceSiblings(excludedRoot: File): List<GitWorktreeEntry> {
        val result = LinkedHashMap<String, GitWorktreeEntry>()
        val visited = HashSet<String>().apply {
            add(excludedRoot.path)
            add(canonicalOrNormalized(rootDir).path)
        }
        val queue = ArrayDeque<Pair<GitManager, Int>>()
        queue.addLast(this to 0)
        while (queue.isNotEmpty()) {
            val (current, depth) = queue.removeFirst()
            if (depth >= MAX_REPO_REFERENCE_DEPTH) continue
            for (candidate in current.resolveDirectRepoReferenceCheckouts()) {
                val candidateRoot = canonicalOrNormalized(candidate.rootDir)
                if (!visited.add(candidateRoot.path)) continue
                val hasUpstream = candidate.resolveDirectRepoReferenceCheckouts().isNotEmpty()
                result[candidateRoot.path] = GitWorktreeEntry(candidateRoot, isMain = !hasUpstream)
                if (hasUpstream) {
                    queue.addLast(candidate to (depth + 1))
                }
            }
        }
        return result.values.toList()
    }

    private fun resolveDirectRepoReferenceCheckouts(): List<GitManager> {
        val layout = resolveCurrentRepoProjectLayout() ?: return emptyList()
        val currentRoot = canonicalOrNormalized(rootDir)
        val localAlternates = readAlternateObjectsDirs(layout.projectGitDir)
        val refWorkspaces = readRepoReferenceWorkspaceRoots(layout, localAlternates)
        if (refWorkspaces.isEmpty()) return emptyList()

        val matches = LinkedHashMap<String, GitManager>()
        for (refWorkspace in refWorkspaces) {
            val candidateDir = canonicalOrNormalized(File(refWorkspace, layout.projectRelPath))
            if (!candidateDir.isDirectory || candidateDir == currentRoot || candidateDir.path in matches) continue
            if (!File(candidateDir, ".git").exists()) continue
            val candidateManager = GitManager(candidateDir)
            if (!candidateManager.hasInitGit) continue
            if (!isSameRepoProject(candidateManager, localAlternates)) continue
            matches[candidateDir.path] = candidateManager
        }
        return matches.values.toList()
    }

    private fun readRepoReferenceWorkspaceRoots(
        layout: RepoProjectLayout,
        localAlternates: Set<File>,
    ): List<File> {
        val workspaces = LinkedHashMap<String, File>()

        fun addWorkspace(raw: File?) {
            val dir = raw?.let(::canonicalOrNormalized) ?: return
            if (!dir.isDirectory || dir == layout.workspaceRoot) return
            workspaces[dir.path] = dir
        }

        val manifestsConfig = File(layout.repoDir, "manifests.git/config")
        if (manifestsConfig.isFile) {
            runCatching {
                val config = FileBasedConfig(manifestsConfig, FS.DETECTED)
                config.load()
                listOfNotNull(
                    config.getString("repo", null, "reference"),
                    config.getString("repo", "syncstate.repo", "reference"),
                ).forEach { rawRef ->
                    val trimmed = rawRef.trim()
                    if (trimmed.isNotEmpty()) {
                        val refDir = if (File(trimmed).isAbsolute) File(trimmed) else File(layout.workspaceRoot, trimmed)
                        addWorkspace(refDir)
                    }
                }
            }
        }

        for (altObjectsDir in localAlternates) {
            extractRepoWorkspaceFromObjectsDir(altObjectsDir)?.let(::addWorkspace)
        }
        return workspaces.values.toList()
    }

    private fun readAlternateObjectsDirs(projectGitDir: File): Set<File> {
        val objectsDir = File(projectGitDir, "objects")
        val alternatesFile = File(objectsDir, "info/alternates")
        if (!alternatesFile.isFile) return emptySet()
        return runCatching {
            val resolvedObjectsDir = canonicalOrNormalized(objectsDir)
            alternatesFile.readLines(Charsets.UTF_8)
                .map { it.trim() }
                .filter { it.isNotEmpty() && !it.startsWith("#") }
                .map { rawPath ->
                    val file = if (File(rawPath).isAbsolute) File(rawPath) else File(resolvedObjectsDir, rawPath)
                    canonicalOrNormalized(file)
                }
                .filter { it.isDirectory }
                .toCollection(LinkedHashSet())
        }.getOrDefault(emptySet())
    }

    private fun isSameRepoProject(other: GitManager, localAlternates: Set<File>): Boolean {
        val localUrl = normalizeRemoteUrl(readOriginConfigValue("url"))
        val otherUrl = normalizeRemoteUrl(other.readOriginConfigValue("url"))
        if (!localUrl.isNullOrBlank() && !otherUrl.isNullOrBlank() && localUrl != otherUrl) {
            return false
        }

        val otherObjects = canonicalOrNormalized(File(other.targetGitDir, "objects"))
        if (otherObjects in localAlternates) return true

        if (!localUrl.isNullOrBlank() && !otherUrl.isNullOrBlank()) {
            return true
        }

        val localProjectName = readOriginConfigValue("projectname")
        val otherProjectName = other.readOriginConfigValue("projectname")
        return !localProjectName.isNullOrBlank() && localProjectName == otherProjectName
    }

    private fun readOriginConfigValue(key: String): String? {
        return runCatching {
            val configFile = File(targetGitDir, "config").takeIf { it.isFile }
                ?: File(commonGitDir, "config").takeIf { it.isFile }
                ?: return@runCatching null
            val config = FileBasedConfig(configFile, FS.DETECTED)
            config.load()
            config.getString("remote", "origin", key)?.trim()?.takeIf { it.isNotEmpty() }
        }.getOrNull()
    }

    private fun normalizeRemoteUrl(rawUrl: String?): String? {
        val trimmed = rawUrl?.trim()?.trimEnd('/') ?: return null
        if (trimmed.isEmpty()) return null
        return trimmed.removeSuffix(".git")
    }

    private fun parseRepoProjectLayout(gitDir: File): RepoProjectLayout? {
        val canonicalGitDir = canonicalOrNormalized(gitDir)
        var cursor: File? = canonicalGitDir.parentFile
        while (cursor != null) {
            if (cursor.name == "projects") {
                val repoDir = cursor.parentFile
                val workspaceRoot = repoDir?.parentFile
                if (repoDir?.name == ".repo" && workspaceRoot != null) {
                    val rel = cursor.toPath().relativize(canonicalGitDir.toPath()).toString().replace('\\', '/')
                    if (!rel.endsWith(".git") || rel.length <= 4) return null
                    val projectRelPath = rel.removeSuffix(".git")
                    val segments = projectRelPath.split('/')
                    if (segments.any { it.isEmpty() || it == "." || it == ".." }) return null
                    return RepoProjectLayout(
                        workspaceRoot = canonicalOrNormalized(workspaceRoot),
                        repoDir = canonicalOrNormalized(repoDir),
                        projectRelPath = projectRelPath,
                        projectGitDir = canonicalGitDir,
                    )
                }
            }
            cursor = cursor.parentFile
        }
        return null
    }

    private fun extractRepoWorkspaceFromObjectsDir(objectsDir: File): File? {
        var child: File = canonicalOrNormalized(objectsDir)
        var parent: File? = child.parentFile
        while (parent != null) {
            if (parent.name == ".repo" && (child.name == "project-objects" || child.name == "projects")) {
                return parent.parentFile?.let(::canonicalOrNormalized)
            }
            child = parent
            parent = parent.parentFile
        }
        return null
    }

    private data class RepoProjectLayout(
        val workspaceRoot: File,
        val repoDir: File,
        val projectRelPath: String,
        val projectGitDir: File,
    )

    private fun isBareRepository(commonDir: File): Boolean {
        return runCatching {
            val configFile = File(commonDir, "config")
            if (!configFile.isFile) return@runCatching false
            val config = FileBasedConfig(configFile, FS.DETECTED)
            config.load()
            config.getBoolean("core", "bare", false)
        }.getOrDefault(false)
    }

    private fun canonicalOrNormalized(file: File): File {
        return runCatching { file.canonicalFile }.getOrElse { file.absoluteFile.normalize() }
    }

    /** Returns the full local branch name (preserving slashes), or null for detached HEAD or unavailable Git state. */
    fun getCurrentBranchName(): String? {
        return try {
            val headFile = File(targetGitDir, "HEAD")
            if (!headFile.isFile) return null
            val content = headFile.readText(Charsets.UTF_8).trim()
            if (content.startsWith("ref: refs/heads/")) {
                content.removePrefix("ref: refs/heads/").trim().takeIf { it.isNotEmpty() }
            } else {
                null
            }
        } catch (_: Exception) {
            null
        }
    }

    /** Returns true when [commitHash] resolves to an existing commit in this repository. */
    fun isCommitResolvable(commitHash: String): Boolean {
        if (commitHash.isBlank()) return false
        return try {
            repository?.use { repo ->
                val id = repo.resolve(commitHash) ?: return false
                RevWalk(repo).use { walk ->
                    walk.parseCommit(id) != null
                }
            } == true
        } catch (_: Exception) {
            false
        }
    }

    /**
     * Returns paths deleted or renamed away between [oldCommit] and [newCommit], plus uncommitted removals/missing files.
     * Used at cache copy/restore boundaries to detect removed classes or resources that incremental overlays cannot erase.
     */
    fun getDeletedOrRenamedOldPaths(oldCommit: String, newCommit: String): List<File> {
        return withGit { git ->
            val oldCommitTree = getCanonicalTreeParser(git, oldCommit)
            val newCommitTree = getCanonicalTreeParser(git, newCommit)
            val diffResult = git.diff()
                .setShowNameAndStatusOnly(true)
                .setOldTree(oldCommitTree)
                .setNewTree(newCommitTree)
                .call()
            val committedDeletedOrRenamed = diffResult.mapNotNull { entry ->
                when (entry.changeType) {
                    org.eclipse.jgit.diff.DiffEntry.ChangeType.DELETE,
                    org.eclipse.jgit.diff.DiffEntry.ChangeType.RENAME -> {
                        if (entry.oldPath != null && entry.oldPath != org.eclipse.jgit.diff.DiffEntry.DEV_NULL) {
                            File(rootDir, entry.oldPath)
                        } else {
                            null
                        }
                    }
                    else -> null
                }
            }
            val status = diffIndex(git.repository, "HEAD")
            val uncommittedRemoved = (status.removed + status.missing).map { File(rootDir, it) }
            (committedDeletedOrRenamed + uncommittedRemoved).distinctBy { it.absoluteFile.normalize().path }
        }
    }

    private val repository: Repository? get() {
        // creates every time to read the newest structure
        return try {
            if (isWorkTree) {
                WorktreeRepositoryBuilder()
                    .setGitDir(gitDir)
                    .setWorktreeGitDir(targetGitDir)
                    .setWorkTree(rootDir)
                    .setMustExist(true)
                    .build()
            } else {
                RepositoryBuilder()
                    .setGitDir(gitDir)
                    .setWorkTree(rootDir)
                    .setMustExist(true)
                    .build()
            }
        } catch (e: Exception) {
            // throw RepositoryNotFoundException if structure is incorrect
            null
        }
    }

    private inline fun <T> withGit(action: (Git) -> T): T {
        // Git.wrap does not close the caller-owned repository.
        return repository.use { action(Git.wrap(it)) }
    }

    override val hasInitGit: Boolean get() {
        if (!gitDir.exists()) {
            return false
        }
        return repository.use { it != null }
    }

    override val name: String? by lazy {
        if (!hasInitGit) {
            return@lazy null
        }
        try {
            val regex = Regex("^\\surl\\s=.*/(.+)$")
            val urlSetting = File(gitDir, "config")
                .readLines(Charset.defaultCharset())
                .find {
                    it.matches(regex)
                } ?: return@lazy null
            var name = regex.find(urlSetting)?.groups?.get(1)?.value ?: return@lazy null
            if (name.endsWith('/')) {
                name = name.substring(0, name.length - 1)
            }
            if (name.endsWith(".git")) {
                name = name.substring(0, name.length - 4)
            }
            return@lazy name
        } catch (e: Exception) {
            return@lazy null
        }
    }

    override val userName: String? by lazy {
        try {
            repository?.use { it.config.getString("user", null, "name") }
        } catch (e: Exception) {
            "get_git_username_failed_${e.message}"
        }
    }

    override val originRemoteUrl: String? get() {
        return try {
            repository?.use { it.config.getString("remote", "origin", "url") }
        } catch (e: Exception) {
            null
        }
    }

    override val remoteUrls: List<String> get() {
        return try {
            repository?.use { repository ->
                val config = repository.config
                config.getSubsections("remote").flatMap { remoteName ->
                    config.getStringList("remote", remoteName, "url").toList()
                }
            } ?: emptyList()
        } catch (e: Exception) {
            emptyList()
        }
    }

    override fun init() {
        Git.init().setDirectory(rootDir)
            .also {
                if (rootDir != gitDir.parentFile) {
                    it.setGitDir(gitDir)
                }
            }
            .call().close()
    }

    override fun deleteGit() {
        gitDir.deleteRecursively()
    }

    override fun getUncommittedFiles(): List<File> {
        withGit { git ->
            val status = diffIndex(git.repository, "HEAD")
            // JGit distinguishes staged modifications (changed) from worktree edits (modified).
            val uncommittedFiles = status.untracked + status.modified + status.removed + status.added + status.changed
            return uncommittedFiles.map {
                File(rootDir, it)
            }
        }
    }

    @Suppress("SameParameterValue")
    private fun diffIndex(repository: Repository, revString: String): Status {
        // refer StatusCommand
        try {
            val diff = IndexDiff(repository, revString, FileTreeIterator(repository))
            // setIgnoreSubmoduleMode(false) will only tell you submodules is changed, no details
            diff.setIgnoreSubmoduleMode(SubmoduleWalk.IgnoreSubmoduleMode.ALL)
            diff.diff()
            return Status(diff)
        } catch (var2: IOException) {
            val e = var2
            throw JGitInternalException(e.message, e)
        }
    }

    override fun resolveCommit(commit: String): String = withGit { git ->
        git.repository.resolve(commit)?.name() ?: throw IllegalArgumentException("Invalid commit: $commit")
    }

    override fun findNearestFirstParentCommit(targetCommit: String, candidateCommits: Set<String>): FirstParentCommitMatch? {
        return withGit { git ->
            val candidateIds = candidateCommits.map { value ->
                git.repository.resolve(value) ?: throw IllegalArgumentException("Invalid candidate commit: $value")
            }.map { it.name() }.toSet()
            val targetId = git.repository.resolve(targetCommit)
                ?: throw IllegalArgumentException("Invalid target commit: $targetCommit")
            RevWalk(git.repository).use { walk ->
                var commit = walk.parseCommit(targetId)
                var distance = 0
                var result: FirstParentCommitMatch? = null
                while (result == null) {
                    if (commit.id.name() in candidateIds) {
                        result = FirstParentCommitMatch(commit.id.name(), distance)
                    } else if (commit.parentCount == 0) {
                        break
                    } else {
                        commit = walk.parseCommit(commit.getParent(0))
                        distance++
                    }
                }
                result
            }
        }
    }

    override fun getChangedFiles(oldCommit: String, newCommit: String): List<File> {
        withGit { git ->
            val oldCommitTree = getCanonicalTreeParser(git, oldCommit)
            val newCommitTree = getCanonicalTreeParser(git, newCommit)
            val diffResult = git.diff()
                .setShowNameAndStatusOnly(true)
                .setOldTree(oldCommitTree)
                .setNewTree(newCommitTree)
                .call()
            return diffResult.map { File(rootDir, it.newPath) }
        }
    }

    @Throws(IOException::class)
    private fun getCanonicalTreeParser(git: Git, commitHash: String): AbstractTreeIterator {
        val commitId = git.repository.resolve(commitHash)
        RevWalk(git.repository).use { walk ->
            val commit: RevCommit = walk.parseCommit(commitId)
            val treeId = commit.tree.id
            git.repository.newObjectReader().use { reader -> return CanonicalTreeParser(null, reader, treeId) }
        }
    }

    override fun addAllAndCommit(message: String) {
        withGit { git ->
            git.add().addFilepattern(".").call()
            git.commit().setMessage(message).call()
        }
    }

    override fun getCurrentBranchCommitSize(): Int {
        withGit { git ->
            return try {
                val commits = git.log().call()
                return commits.count()
            } catch (e: NoHeadException) {
                0
            }
        }
    }

    override fun getLastCommitHash(): String? {
        try {
            withGit { git ->
                val head = git.repository.resolve("HEAD") ?: return null
                val commit = git.repository.resolve(head.name())
                return commit.name()
            }
        } catch (e: RepositoryNotFoundException) {
            return null
        }
    }

    override fun filterChangedFiles(commitHash: String, files: List<File>): List<File> {
        if (files.isEmpty()) {
            return emptyList()
        }
        val relativePaths = files.map { file ->
            file.relativeToOrSelf(rootDir).path.replace('\\', '/')
        }
        val status = repository.use { repository ->
            val diff = IndexDiff(repository, commitHash, FileTreeIterator(repository))
            diff.setIgnoreSubmoduleMode(SubmoduleWalk.IgnoreSubmoduleMode.ALL)
            diff.setFilter(PathFilterGroup.createFromStrings(relativePaths))
            diff.diff()
            Status(diff)
        }

        val changedFiles = status.uncommittedChanges.map { File(rootDir, it) }
        val untrackedFiles = status.untracked.map { File(rootDir, it) }
        val untrackedDirs = status.untrackedFolders
        val filesInUntrackedDirs = files.filter { file ->
            val relPath = file.relativeToOrSelf(rootDir).path.replace('\\', '/')
            untrackedDirs.any { dir ->
                relPath.startsWith("$dir/") || relPath == dir
            }
        }
        return (changedFiles + untrackedFiles + filesInUntrackedDirs).distinct()
    }

    override fun getLastCommitFileContent(commitId: String, file: File, outputFile: File): Boolean {
        try {
            val filePath = file.relativeToOrSelf(rootDir).path
            withGit { git ->
                val lastCommitHash = git.repository.resolve(commitId) ?: return false
                RevWalk(git.repository).use { revWalk ->
                    val commit: RevCommit = revWalk.parseCommit(lastCommitHash)
                    // and using commits tree find the path
                    val tree = commit.tree
                    TreeWalk(git.repository).use { treeWalk ->
                        treeWalk.addTree(tree)
                        treeWalk.isRecursive = true
                        treeWalk.filter = PathFilter.create(filePath)
                        check(treeWalk.next()) { "Did not find expected file 'README.md'" }

                        val objectId: ObjectId = treeWalk.getObjectId(0)
                        val loader: ObjectLoader = git.repository.open(objectId)

                        // and then one can the loader to read the file
                        outputFile.parentFile.mkdirs()
                        outputFile.delete()
                        outputFile.createNewFile()
                        outputFile.outputStream().use { output ->
                            loader.copyTo(output)
                        }
                        return true
                    }
                }
            }
        } catch (e: Exception) {
            return false
        }
    }

    companion object {
        private const val MAX_REPO_REFERENCE_DEPTH = 4

        fun createGitManagerAndTrySearchParent(dir: File): IGitManager {
            var rootDir: File? = dir
            while (rootDir != null) {
                val gitManager = GitManager(rootDir)
                if (gitManager.hasInitGit) {
                    return gitManager
                }
                rootDir = rootDir.parentFile
            }
            return GitManager(dir)
        }

        private fun getGitDir(dir: File): File {
            var gitDir = File(dir, ".git")
            if (gitDir.isFile) {
                // submodule or subtree
                val content = gitDir.readText()
                if (content.startsWith("gitdir:")) {
                    val path = content.substringAfter("gitdir:").trim()
                    if (path.isNotEmpty()) {
                        gitDir = if (File(path).isAbsolute) {
                            File(path)
                        } else {
                            File(dir, path)
                        }
                    }
                }
            }
            return gitDir
        }
    }
}

/** Represents a sibling Git working tree discovered from a shared common `.git` directory. */
data class GitWorktreeEntry(
    val rootDir: File,
    val isMain: Boolean,
)
