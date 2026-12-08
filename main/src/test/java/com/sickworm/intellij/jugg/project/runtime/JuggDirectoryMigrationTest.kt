package com.sickworm.intellij.jugg.project.runtime

import org.junit.Test
import java.nio.file.Files
import kotlin.test.*

class JuggDirectoryMigrationTest {
    @get:org.junit.Rule val isolatedHome = com.sickworm.intellij.jugg.mock.IsolatedHomeRule()
    @Test fun locatorFallsBackOnMalformedOrRelativeContent() {
        val home = java.io.File(System.getProperty("user.home"))
        try {
            val locator = home.resolve(".juggdir")
            for (content in listOf("broken", "juggdir: relative", "juggdir: ", "other: /tmp", "juggdir: /a\njuggdir: /b")) {
                locator.writeText(content)
                assertEquals(home.resolve(".jugg"), JuggGlobalPathManager.configuredRootDir)
            }
            val target = home.resolve("space directory")
            locator.writeText("juggdir: ${target.absolutePath}\n")
            assertEquals(target.canonicalFile, JuggGlobalPathManager.configuredRootDir.canonicalFile)
        } finally { home.deleteRecursively() }
    }

    @Test fun migrationPublishesOnlyAfterCopyAndCleansOldRootOnRestart() {
        val home = Files.createTempDirectory("jugg-migration").toFile()
        try {
            val actualSource = home.resolve("actual-old").apply { mkdirs() }
            val source = home.resolve("old")
            Files.createSymbolicLink(source.toPath(), actualSource.toPath())
            source.resolve("settings.json").writeText("{\"enabled\":true}")
            val external = home.resolve("external").apply { mkdirs() }
            external.resolve("keep").writeText("untouched")
            Files.createSymbolicLink(source.resolve("external-link").toPath(), external.toPath())
            val target = home.resolve("new \$cache dir")
            source.resolve("standalone/bin").mkdirs()
            source.resolve("standalone/bin/jugg-standalone").writeText("#!/bin/sh\nJAVA_CMD=/bin/echo\nexec \"\$JAVA_CMD\" -cp \"${source.absolutePath}/hot_update/jars/*\" Fake\n")
            source.resolve("bin").mkdirs()
            source.resolve("bin/jugg").writeText("#!/bin/sh\n")
            val cli = home.resolve(".local/bin/jugg")
            cli.parentFile.mkdirs()
            Files.createSymbolicLink(cli.toPath(), source.resolve("bin/jugg").toPath())
            val hooks = home.resolve(".claude/settings.json")
            hooks.parentFile.mkdirs()
            source.resolve("skills/hooks").mkdirs()
            source.resolve("skills/hooks/start.py").writeText("print('hook-ok')")
            val hookCommand = "python3 \"${source.absolutePath}/skills/hooks/start.py\""
            hooks.writeText(com.google.gson.Gson().toJson(mapOf("command" to hookCommand)))
            JuggGlobalDirectoryMigration(source, home).prepare(target)
            assertTrue(source.isDirectory)
            assertEquals(source.resolve("settings.json").readText(), target.resolve("settings.json").readText())
            assertEquals(target.canonicalFile, JuggGlobalPathManager.configuredRootDir.canonicalFile)
            val marker = target.resolve(".migration.properties")
            marker.writeText(marker.readText().replace("pid=${ProcessHandle.current().pid()}", "pid=-1"))
            JuggGlobalDirectoryMigration(target, home).cleanupPreviousRoot()
            assertFalse(source.exists())
            assertFalse(Files.isSymbolicLink(source.toPath()))
            assertFalse(actualSource.exists())
            assertEquals("untouched", external.resolve("keep").readText())
            assertTrue(target.resolve("settings.json").isFile)
            assertEquals(target.resolve("bin/jugg").canonicalFile, cli.canonicalFile)
            val repairedHook = com.google.gson.JsonParser.parseString(hooks.readText()).asJsonObject.get("command").asString
            val hookProcess = ProcessBuilder("sh", "-c", repairedHook).start()
            assertEquals("hook-ok", hookProcess.inputStream.bufferedReader().readText().trim())
            assertEquals(0, hookProcess.waitFor())
            val launch = ProcessBuilder("sh", target.resolve("standalone/bin/jugg-standalone").path).start()
            val arguments = launch.inputStream.bufferedReader().readText()
            assertEquals(0, launch.waitFor())
            assertTrue(arguments.contains("-Djugg.root.dir=${target.canonicalPath}"))
            assertTrue(arguments.contains("${target.canonicalPath}/hot_update/jars/*"))
            val third = home.resolve("third")
            JuggGlobalDirectoryMigration(target, home).prepare(third)
            val secondMarker = third.resolve(".migration.properties")
            secondMarker.writeText(secondMarker.readText().replace("pid=${ProcessHandle.current().pid()}", "pid=-1"))
            JuggGlobalDirectoryMigration(third, home).cleanupPreviousRoot()
            assertFalse(target.exists())
            val nextHook = com.google.gson.JsonParser.parseString(hooks.readText()).asJsonObject.get("command").asString
            val nextHookProcess = ProcessBuilder("sh", "-c", nextHook).start()
            assertEquals("hook-ok", nextHookProcess.inputStream.bufferedReader().readText().trim())
            assertEquals(0, nextHookProcess.waitFor())
            val secondLaunch = ProcessBuilder("sh", third.resolve("standalone/bin/jugg-standalone").path).start()
            val secondArguments = secondLaunch.inputStream.bufferedReader().readText()
            assertEquals(0, secondLaunch.waitFor())
            assertTrue(secondArguments.contains("-Djugg.root.dir=${third.canonicalPath}"))
            assertTrue(secondArguments.contains("${third.canonicalPath}/hot_update/jars/*"))
        } finally { home.deleteRecursively() }
    }

    @Test fun migrationBacksUpAnOpenWalDatabase() {
        val home = Files.createTempDirectory("jugg-migration-db").toFile()
        try {
            Class.forName("org.sqlite.JDBC")
            val source = home.resolve("old").apply { mkdirs() }
            val target = home.resolve("new")
            java.sql.DriverManager.getConnection("jdbc:sqlite:${source.resolve("action.db")}").use { connection ->
                connection.createStatement().use { statement ->
                    statement.execute("PRAGMA journal_mode=WAL")
                    statement.execute("CREATE TABLE records(value TEXT)")
                    statement.execute("INSERT INTO records VALUES ('retained')")
                }
                JuggGlobalDirectoryMigration(source, home).prepare(target)
                java.sql.DriverManager.getConnection("jdbc:sqlite:${target.resolve("action.db")}").use { copy ->
                    copy.createStatement().use { statement ->
                        statement.executeQuery("SELECT value FROM records").use {
                            assertTrue(it.next())
                            assertEquals("retained", it.getString(1))
                        }
                    }
                }
            }
        } finally { home.deleteRecursively() }
    }

    @Test fun invalidDestinationDoesNotPublishLocatorOrRemoveUserFiles() {
        val home = Files.createTempDirectory("jugg-migration-fail").toFile()
        try {
            val source = home.resolve("old").apply { mkdirs() }
            val target = home.resolve("new").apply { mkdirs() }
            target.resolve("user-file").writeText("keep")
            assertFailsWith<IllegalArgumentException> { JuggGlobalDirectoryMigration(source, home).prepare(target) }
            assertFalse(home.resolve(".juggdir").exists())
            assertEquals("keep", target.resolve("user-file").readText())
            assertFailsWith<IllegalArgumentException> { JuggGlobalDirectoryMigration(source, home).prepare(source.resolve("nested")) }
        } finally { home.deleteRecursively() }
    }

    @Test fun cleanupPreviousRootSurvivesMalformedAgentConfigAndRelocatesBomConfig() {
        val home = Files.createTempDirectory("jugg-migration-malformed-hooks").toFile()
        try {
            val source = home.resolve("old").apply { mkdirs() }
            source.resolve("settings.json").writeText("{\"enabled\":true}")
            source.resolve("skills/hooks").mkdirs()
            source.resolve("skills/hooks/start.py").writeText("print('hook-ok')")
            val target = home.resolve("new")

            val sourcePath = source.absolutePath.replace('\\', '/')
            val malformedCursorContent = """{"hooks": {"stop": [],}}"""
            val cursorHooks = home.resolve(".cursor/hooks.json").apply {
                parentFile.mkdirs()
                writeText(malformedCursorContent)
            }
            val malformedCodexContent = """{"hooks": {"Stop": [{"command": "python3 \"$sourcePath/skills/hooks/stop.py\"",}]}}"""
            val codexHooks = home.resolve(".codex/hooks.json").apply {
                parentFile.mkdirs()
                writeText(malformedCodexContent)
            }
            val claudeHooks = home.resolve(".claude/settings.json").apply {
                parentFile.mkdirs()
                val hookCommand = "python3 \"$sourcePath/skills/hooks/start.py\""
                writeText("\uFEFF" + com.google.gson.Gson().toJson(mapOf("command" to hookCommand)))
            }

            JuggGlobalDirectoryMigration(source, home).prepare(target)
            val marker = target.resolve(".migration.properties")
            marker.writeText(marker.readText().replace("pid=${ProcessHandle.current().pid()}", "pid=-1"))

            JuggGlobalDirectoryMigration(target, home).cleanupPreviousRoot()

            assertFalse(source.exists())
            assertFalse(marker.exists())
            assertEquals(malformedCursorContent, cursorHooks.readText())
            assertEquals(malformedCodexContent, codexHooks.readText())
            val targetPath = target.canonicalPath.replace('\\', '/')
            val repairedHook = com.google.gson.JsonParser.parseString(claudeHooks.readText()).asJsonObject.get("command").asString
            assertTrue(repairedHook.contains("$targetPath/skills/hooks/start.py"))
            assertFalse(repairedHook.contains(sourcePath))
        } finally { home.deleteRecursively() }
    }

    @Test fun prepareAndCleanupRejectMigrationWhenAnotherStudioLeaseIsActive() {
        val userHome = JuggGlobalPathManager.currentUserHome
        val workspace = Files.createTempDirectory("jugg-migration-dual-studio").toFile()
        val holders = mutableListOf<Process>()
        try {
            val source = workspace.resolve("old").apply { mkdirs() }
            source.resolve("settings.json").writeText("{\"enabled\":true}")
            source.resolve("hot_update").mkdirs()
            source.resolve("hot_update/state.txt").writeText("keep-me")
            val target = workspace.resolve("new")
            val stagedTarget = workspace.resolve("staged-new").apply { mkdirs() }
            // Simulate another Android Studio JVM whose project was closed while its process lease stays active.
            holders += startLeaseHolder("idea", source, workspace.resolve("other-studio.ready"), workspace.resolve("other-studio.err"))

            JuggProcessLease.acquire("idea", source).use {
                val prepareEx = assertFailsWith<IllegalStateException> {
                    JuggGlobalDirectoryMigration(source, userHome).prepare(target)
                }
                assertTrue(
                    prepareEx.message?.contains("Close other Android Studio instances before moving Jugg storage.") == true,
                    "Unexpected prepare rejection message: ${prepareEx.message}",
                )
                assertFalse(userHome.resolve(".juggdir").exists(), ".juggdir must not be published on active-lease rejection")
                assertEquals(userHome.resolve(".jugg").canonicalFile, JuggGlobalPathManager.configuredRootDir.canonicalFile)
                assertFalse(target.exists(), "Destination directory must not remain created on active-lease rejection")
                assertEquals("{\"enabled\":true}", source.resolve("settings.json").readText())
                assertEquals("keep-me", source.resolve("hot_update/state.txt").readText())
            }

            // Even after restart, cleanupPreviousRoot must refuse while another Studio still holds a live lease on old root.
            val marker = stagedTarget.resolve(".migration.properties")
            val properties = java.util.Properties().apply {
                setProperty("old", source.canonicalPath)
                setProperty("oldAlias", source.absolutePath)
                setProperty("new", stagedTarget.canonicalPath)
                setProperty("pid", "-1")
            }
            marker.outputStream().use { properties.store(it, "pending migration") }
            val cleanupEx = assertFailsWith<IllegalStateException> {
                JuggGlobalDirectoryMigration(stagedTarget, userHome).cleanupPreviousRoot()
            }
            assertTrue(
                cleanupEx.message?.contains("Another Android Studio still uses") == true,
                "Unexpected cleanup rejection message: ${cleanupEx.message}",
            )
            assertTrue(source.resolve("settings.json").isFile, "Old root must remain untouched while another Studio uses it")
            assertTrue(marker.isFile, "Migration marker must remain intact when cleanup is rejected")
        } finally {
            holders.forEach(::stopProcess)
            workspace.deleteRecursively()
        }
    }

    @Test fun prepareAllowsMigrationWithOwnLeaseStaleLocksAndReleasedLease() {
        val userHome = JuggGlobalPathManager.currentUserHome
        val workspace = Files.createTempDirectory("jugg-migration-own-stale-lease").toFile()
        val holders = mutableListOf<Process>()
        try {
            val source = workspace.resolve("old").apply { mkdirs() }
            val otherRoot = workspace.resolve("other-root").apply { mkdirs() }
            source.resolve("settings.json").writeText("{\"enabled\":true}")
            val target = workspace.resolve("new")

            // Populate stale/unlocked and malformed lease files alongside an unrelated-root IDEA lease and a standalone lease.
            val leaseDir = JuggGlobalPathManager.processLeaseDir.apply { mkdirs() }
            leaseDir.resolve("999999-stale.lock").writeText("idea\n999999\n${source.canonicalPath}")
            leaseDir.resolve("corrupted.lock").writeBytes(byteArrayOf(0, 1, 2))
            leaseDir.resolve("ignored.txt").writeText("not-a-lease")
            // Acquire and immediately release a lease to verify released leases do not block migration.
            JuggProcessLease.acquire("idea", source).close()

            holders += startLeaseHolder("idea", otherRoot, workspace.resolve("other-root.ready"), workspace.resolve("other-root.err"))
            holders += startLeaseHolder("standalone", source, workspace.resolve("standalone.ready"), workspace.resolve("standalone.err"))

            JuggProcessLease.acquire("idea", source).use {
                JuggGlobalDirectoryMigration(source, userHome).prepare(target)
                assertTrue(userHome.resolve(".juggdir").isFile, ".juggdir should be published when only current Studio uses root")
                assertEquals(target.canonicalFile, JuggGlobalPathManager.configuredRootDir.canonicalFile)
                assertEquals("{\"enabled\":true}", target.resolve("settings.json").readText())
                assertTrue(target.resolve(".migration.properties").isFile)
                assertEquals("{\"enabled\":true}", source.resolve("settings.json").readText())
            }
        } finally {
            holders.forEach(::stopProcess)
            workspace.deleteRecursively()
        }
    }

    @Test fun prepareSucceedsOnceConflictingStudioProcessExits() {
        val userHome = JuggGlobalPathManager.currentUserHome
        val workspace = Files.createTempDirectory("jugg-migration-after-exit").toFile()
        val holders = mutableListOf<Process>()
        try {
            val source = workspace.resolve("old").apply { mkdirs() }
            source.resolve("settings.json").writeText("{\"v\":1}")
            val target = workspace.resolve("new")
            val otherStudio = startLeaseHolder("idea", source, workspace.resolve("conflicting.ready"), workspace.resolve("conflicting.err"))
            holders += otherStudio

            JuggProcessLease.acquire("idea", source).use {
                assertFailsWith<IllegalStateException> {
                    JuggGlobalDirectoryMigration(source, userHome).prepare(target)
                }
                assertFalse(userHome.resolve(".juggdir").exists())
                assertFalse(target.exists())

                otherStudio.destroyForcibly()
                assertTrue(otherStudio.waitFor(5, java.util.concurrent.TimeUnit.SECONDS))

                JuggGlobalDirectoryMigration(source, userHome).prepare(target)
                assertEquals(target.canonicalFile, JuggGlobalPathManager.configuredRootDir.canonicalFile)
                assertEquals("{\"v\":1}", target.resolve("settings.json").readText())
            }
        } finally {
            holders.forEach(::stopProcess)
            workspace.deleteRecursively()
        }
    }

    @Test fun prepareAndCleanupFailClosedWhenLeaseDirectoryIsCorruptedOrUnreadable() {
        val userHome = JuggGlobalPathManager.currentUserHome
        val workspace = Files.createTempDirectory("jugg-migration-bad-lease-dir").toFile()
        val leaseDir = JuggGlobalPathManager.processLeaseDir
        try {
            val source = workspace.resolve("old").apply { mkdirs() }
            source.resolve("settings.json").writeText("{\"safe\":true}")
            val target = workspace.resolve("new")
            val stagedTarget = workspace.resolve("staged-new").apply { mkdirs() }

            // 1. Lease path replaced by a regular file makes listFiles() return null across all OSes.
            leaseDir.deleteRecursively()
            leaseDir.parentFile?.mkdirs()
            leaseDir.writeText("corrupted-lease-dir-file")

            val filePrepareEx = assertFailsWith<IllegalStateException> {
                JuggGlobalDirectoryMigration(source, userHome).prepare(target)
            }
            assertTrue(
                filePrepareEx.message?.contains("Cannot list process leases") == true,
                "Unexpected error for non-directory lease path: ${filePrepareEx.message}",
            )
            assertFalse(userHome.resolve(".juggdir").exists())
            assertFalse(target.exists())
            assertEquals("{\"safe\":true}", source.resolve("settings.json").readText())

            val marker = stagedTarget.resolve(".migration.properties")
            val properties = java.util.Properties().apply {
                setProperty("old", source.canonicalPath)
                setProperty("oldAlias", source.absolutePath)
                setProperty("new", stagedTarget.canonicalPath)
                setProperty("pid", "-1")
            }
            marker.outputStream().use { properties.store(it, "pending migration") }
            val fileCleanupEx = assertFailsWith<IllegalStateException> {
                JuggGlobalDirectoryMigration(stagedTarget, userHome).cleanupPreviousRoot()
            }
            assertTrue(
                fileCleanupEx.message?.contains("Cannot list process leases") == true,
                "Unexpected cleanup error for non-directory lease path: ${fileCleanupEx.message}",
            )
            assertTrue(source.resolve("settings.json").isFile)
            assertTrue(marker.isFile)

            // 2. Unreadable lease directory (chmod 000 on POSIX non-root) also fails closed without modifying state.
            assertTrue(leaseDir.delete())
            assertTrue(leaseDir.mkdirs())
            if (leaseDir.setReadable(false, false) && leaseDir.listFiles() == null) {
                try {
                    val permEx = assertFailsWith<IllegalStateException> {
                        JuggGlobalDirectoryMigration(source, userHome).prepare(target)
                    }
                    assertTrue(
                        permEx.message?.contains("Cannot list process leases") == true,
                        "Unexpected error for unreadable lease dir: ${permEx.message}",
                    )
                    assertFalse(userHome.resolve(".juggdir").exists())
                    assertFalse(target.exists())
                    assertEquals("{\"safe\":true}", source.resolve("settings.json").readText())
                } finally {
                    leaseDir.setReadable(true, false)
                }
            }
        } finally {
            leaseDir.setReadable(true, false)
            leaseDir.deleteRecursively()
            workspace.deleteRecursively()
        }
    }

    private fun startLeaseHolder(
        type: String,
        root: java.io.File,
        readyFile: java.io.File,
        stderrFile: java.io.File,
    ): Process {
        readyFile.delete()
        stderrFile.delete()
        val process = ProcessBuilder(
            java.io.File(System.getProperty("java.home"), "bin/java").path,
            "-Duser.home=${JuggGlobalPathManager.currentUserHome}",
            "-Djugg.process.lease.dir=${JuggGlobalPathManager.processLeaseDir.path}",
            "-cp",
            System.getProperty("java.class.path"),
            JuggDirectoryMigrationTest::class.java.name,
            type,
            root.path,
            readyFile.path,
        ).redirectError(stderrFile).start()
        try {
            val deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(15)
            while (System.nanoTime() < deadline) {
                if (readyFile.isFile && readyFile.length() > 0L) {
                    return process
                }
                if (!process.isAlive) {
                    val stderr = stderrFile.takeIf { it.isFile }?.readText().orEmpty()
                    throw IllegalStateException(
                        "Lease holder ($type) exited early with code ${process.exitValue()}: $stderr",
                    )
                }
                Thread.sleep(20)
            }
            val stderr = stderrFile.takeIf { it.isFile }?.readText().orEmpty()
            throw IllegalStateException("Timed out waiting for lease holder ($type) ready file $readyFile: $stderr")
        } catch (t: Throwable) {
            stopProcess(process)
            throw t
        }
    }

    private fun stopProcess(process: Process) {
        process.destroyForcibly()
        process.waitFor(5, java.util.concurrent.TimeUnit.SECONDS)
    }

    companion object {
        @JvmStatic fun main(args: Array<String>) {
            val type = args[0]
            val root = java.io.File(args[1])
            val readyFile = java.io.File(args[2])
            JuggProcessLease.acquire(type, root).use {
                val tempReady = java.io.File(readyFile.parentFile, "${readyFile.name}.tmp")
                tempReady.writeText("ready")
                Files.move(
                    tempReady.toPath(),
                    readyFile.toPath(),
                    java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING,
                )
                System.`in`.read()
            }
        }
    }
}
