package com.sickworm.intellij.jugg.git

import org.junit.After
import org.junit.Before
import org.junit.Test
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class GitManagerWorktreeTest : GitManagerTest() {

    private val originGitManager = gitManager
    private val applicationWorktreeDir = File(
        originGitManager.rootDir.parentFile,
        "${originGitManager.rootDir.name}_worktree",
    )

    init {
        gitManager = GitManager(applicationWorktreeDir)
    }

    override fun testInit() {
        applicationWorktreeDir.deleteRecursively()
        originGitManager.init()
        originGitManager.addAllAndCommit("first commit")

        // init gitManager with worktree by cmd
        val cmd = "git worktree add -b my_worktree $applicationWorktreeDir"
        println(cmd)
        val process = ProcessBuilder()
            .directory(originGitManager.rootDir)
            .command(cmd.split(" "))
            .start()
        println(process.inputStream.bufferedReader().readText())
        println(process.errorStream.bufferedReader().readText())
        val result = process.waitFor()
        assertEquals(0, result)
        assertTrue(applicationWorktreeDir.isDirectory)

        // make some difference with origin branch
        assertTrue(gitManager.hasInitGit)
        val newFile = File(applicationWorktreeDir, "worktree_diff.txt")
        val newFile2 = File(applicationWorktreeDir, "commit_file.txt")
        val newFile3 = File(applicationWorktreeDir, "commit_file_1.txt")
        newFile.writeText("worktree diff")
        newFile2.writeText("worktree diff2")
        newFile3.writeText("worktree diff3")
        gitManager.addAllAndCommit("second commit")
    }

    @Test
    fun testDetachedHeadWorktree() {
        val detachedWorktreeDir = File(
            originGitManager.rootDir.parentFile,
            "${originGitManager.rootDir.name}_detached_worktree",
        )
        detachedWorktreeDir.deleteRecursively()
        try {
            originGitManager.init()
            originGitManager.addAllAndCommit("initial commit")
            val firstCommitHash = originGitManager.getLastCommitHash()!!

            // Advance main repo so its HEAD differs from the detached worktree's HEAD.
            File(originGitManager.rootDir, "main_only.txt").writeText("main branch change")
            originGitManager.addAllAndCommit("main second commit")
            val mainCommitHash = originGitManager.getLastCommitHash()!!
            assertNotEquals(firstCommitHash, mainCommitHash)

            runGitCommand(
                originGitManager.rootDir,
                listOf("git", "worktree", "add", "--detach", detachedWorktreeDir.absolutePath, firstCommitHash),
            )

            val detachedGitManager = GitManager(detachedWorktreeDir)
            assertTrue(detachedGitManager.hasInitGit)
            assertEquals(firstCommitHash, detachedGitManager.getLastCommitHash())
            assertEquals(firstCommitHash, detachedGitManager.resolveCommit("HEAD"))
            assertTrue(detachedGitManager.getUncommittedFiles().isEmpty())

            // Modify a tracked file and add an untracked file in the detached worktree.
            val seedFile = File(detachedWorktreeDir, "seed.txt")
            val untrackedFile = File(detachedWorktreeDir, "untracked_detached.txt")
            seedFile.writeText("seed modified in detached worktree")
            untrackedFile.writeText("untracked in detached worktree")
            assertEquals(
                listOf(seedFile, untrackedFile).sortedBy { it.name },
                detachedGitManager.getUncommittedFiles().sortedBy { it.name },
            )

            // Create a new detached commit and verify diffing against the base commit via HEAD.
            runGitCommand(detachedWorktreeDir, listOf("git", "add", "."))
            runGitCommand(
                detachedWorktreeDir,
                listOf("git", "-c", "user.name=Test", "-c", "user.email=test@example.com", "commit", "-m", "detached commit"),
            )
            val detachedCommitHash = runGitCommand(detachedWorktreeDir, listOf("git", "rev-parse", "HEAD"))
            assertNotEquals(firstCommitHash, detachedCommitHash)
            assertNotEquals(mainCommitHash, detachedCommitHash)

            assertEquals(detachedCommitHash, detachedGitManager.getLastCommitHash())
            assertEquals(detachedCommitHash, detachedGitManager.resolveCommit("HEAD"))
            assertTrue(detachedGitManager.getUncommittedFiles().isEmpty())
            assertEquals(
                listOf(seedFile, untrackedFile).sortedBy { it.name },
                detachedGitManager.getChangedFiles(firstCommitHash, "HEAD").sortedBy { it.name },
            )
            assertEquals(
                listOf(seedFile, untrackedFile).sortedBy { it.name },
                detachedGitManager.getChangedFiles(firstCommitHash, detachedCommitHash).sortedBy { it.name },
            )
        } finally {
            detachedWorktreeDir.deleteRecursively()
            File(originGitManager.rootDir, "main_only.txt").delete()
        }
    }

    private fun runGitCommand(dir: File, command: List<String>): String {
        val process = ProcessBuilder()
            .directory(dir)
            .command(command)
            .redirectErrorStream(true)
            .start()
        val output = process.inputStream.bufferedReader().readText().trim()
        val exitCode = process.waitFor()
        assertEquals(0, exitCode, "Command failed (${command.joinToString(" ")}): $output")
        return output
    }

    @Before
    @After
    override fun deleteGit() {
        super.deleteGit()
        originGitManager.deleteGit()
    }
}
