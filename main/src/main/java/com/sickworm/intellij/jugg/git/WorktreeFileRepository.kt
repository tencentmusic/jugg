package com.sickworm.intellij.jugg.git

import org.eclipse.jgit.internal.storage.file.FileRepository
import org.eclipse.jgit.lib.*
import java.io.File

/**
 * WorktreeFileRepository wrapper that redirects HEAD ref operations to the worktree-local HEAD file.
 * Collaboration: Constructed by [WorktreeRepositoryBuilder.build] and used by [GitManager] when operating inside git worktrees.
 * Data Contract: Only `HEAD` refs are redirected; non-HEAD refs are passed through to the original [RefDatabase].
 */
class WorktreeFileRepository(
    builder: BaseRepositoryBuilder<*, *>,
    private val worktreeGitDir: File,
) : FileRepository(builder) {

    private val originRefs: RefDatabase get() = super.getRefDatabase()

    /**
     * redirect "HEAD" in .git/HEAD to "HEAD" in realHeadFile(e.g. .git/worktree/project_a/HEAD)
     */
    private val refsWrapper = object : RefDatabase() {
        override fun create() {
            originRefs.create()
        }

        override fun close() {
            originRefs.close()
        }

        override fun isNameConflicting(p0: String?): Boolean {
            return originRefs.isNameConflicting(p0)
        }

        override fun newUpdate(p0: String?, p1: Boolean): RefUpdate {
            return originRefs.newUpdate(p0.redirectHeadToWorktreeHead(), p1)
        }

        override fun newRename(p0: String?, p1: String?): RefRename {
            return originRefs.newRename(p0.redirectHeadToWorktreeHead(), p1)
        }

        override fun exactRef(p0: String?): Ref? {
            if (p0 == Constants.HEAD) {
                return resolveWorktreeHeadRef()
            }
            return originRefs.exactRef(p0)
        }

        @Suppress("DEPRECATION")
        @Deprecated("Deprecated in Java")
        override fun getRefs(p0: String?): MutableMap<String, Ref> {
            if (p0 == Constants.HEAD) {
                val headRef = resolveWorktreeHeadRef() ?: return mutableMapOf()
                return mutableMapOf(Constants.HEAD to headRef)
            }
            val refs = originRefs.getRefs(p0)
            if (p0 == RefDatabase.ALL) {
                val headRef = resolveWorktreeHeadRef()
                val updated = refs.toMutableMap()
                if (headRef != null) {
                    updated[Constants.HEAD] = headRef
                } else {
                    updated.remove(Constants.HEAD)
                }
                return updated
            }
            return refs
        }

        override fun getAdditionalRefs(): MutableList<Ref> {
            return originRefs.additionalRefs
        }

        override fun peel(p0: Ref?): Ref {
            return originRefs.peel(p0)
        }
    }

    private fun readWorktreeHead(): String? {
        val headFile = File(worktreeGitDir, Constants.HEAD)
        if (!headFile.exists()) {
            return null
        }
        return headFile.readText(Charsets.UTF_8).trim()
    }

    private fun resolveWorktreeHeadRef(): Ref? {
        val headContent = readWorktreeHead() ?: return originRefs.exactRef(Constants.HEAD)
        return when {
            headContent.startsWith(SYMREF_PREFIX) -> {
                originRefs.exactRef(headContent.substring(SYMREF_PREFIX.length).trim())
            }
            ObjectId.isId(headContent) -> {
                ObjectIdRef.Unpeeled(Ref.Storage.LOOSE, Constants.HEAD, ObjectId.fromString(headContent))
            }
            else -> originRefs.exactRef(headContent)
        }
    }

    private fun String?.redirectHeadToWorktreeHead(): String? {
        if (this != Constants.HEAD) {
            return this
        }
        val headContent = readWorktreeHead() ?: return Constants.HEAD
        return if (headContent.startsWith(SYMREF_PREFIX)) {
            headContent.substring(SYMREF_PREFIX.length).trim()
        } else {
            headContent
        }
    }

    override fun getRefDatabase(): RefDatabase {
        return refsWrapper
    }

    companion object {
        private const val SYMREF_PREFIX = "ref: "
    }
}
