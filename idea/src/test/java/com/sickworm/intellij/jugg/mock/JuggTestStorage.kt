package com.sickworm.intellij.jugg.mock

import com.sickworm.intellij.jugg.project.runtime.JuggGlobalPathManager
import org.junit.rules.TestRule
import org.junit.runners.model.Statement
import java.nio.file.Files

internal fun isolateJuggTestStorage(vararg entries: String): TestRule = TestRule { base, _ ->
    object : Statement() {
        override fun evaluate() = withIsolatedJuggTestStorage(*entries) { base.evaluate() }
    }
}

internal fun withIsolatedJuggTestStorage(vararg entries: String, run: () -> Unit) {
    // The runtime selects its root once. Reset only the entries this test owns.
    val root = JuggGlobalPathManager.rootDir
    check(root.absolutePath == System.getProperty("jugg.root.dir") && root.name == "test-jugg-home")
    Files.createDirectories(root.toPath())
    val backupDir = Files.createTempDirectory(root.toPath(), "test-backup-").toFile()
    val isolated = mutableListOf<String>()
    try {
        for (entry in entries) {
            val path = root.resolve(entry)
            if (path.exists()) Files.move(path.toPath(), backupDir.resolve(entry).toPath())
            isolated += entry
        }
        run()
    } finally {
        for (entry in isolated.asReversed()) {
            val path = root.resolve(entry)
            check(path.deleteRecursively()) { "Could not clean test storage at $path" }
            val backup = backupDir.resolve(entry)
            if (backup.exists()) Files.move(backup.toPath(), path.toPath())
        }
        check(backupDir.delete()) { "Could not remove test backup at $backupDir" }
    }
}
