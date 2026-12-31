package com.sickworm.intellij.jugg.cmdline.base

import com.sickworm.intellij.jugg.cmdline.StdLogger
import com.sickworm.intellij.jugg.project.info.JuggProjectInfo
import com.sickworm.intellij.jugg.project.info.ModuleInfo
import com.sickworm.intellij.jugg.project.runtime.JuggPathManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class LibrariesBackupHelperTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun backupCopiesExternalAgpR8ClasspathIntoLibrariesBackupDir() {
        val projectDir = temporaryFolder.newFolder("project")
        val agpR8Classpath = temporaryFolder.newFile("r8-9.0.jar").apply {
            writeText("fake-agp-r8-bytes")
        }
        val pathManager = JuggPathManager(projectDir)
        val projectInfo = JuggProjectInfo(
            modules = mapOf("app" to ModuleInfo.virtualModule.copy(name = "app")),
            agpR8Classpath = agpR8Classpath,
        )

        val result = LibrariesBackupHelper(
            pathManager = pathManager,
            projectInfo = projectInfo,
            logger = StdLogger("LibrariesBackupHelperTest"),
        ).backup()

        val backedUpR8 = result.agpR8Classpath
        assertNotNull(backedUpR8)
        assertNotEquals(agpR8Classpath, backedUpR8)
        assertTrue(
            "External agpR8Classpath must be copied under librariesBackupDir: $backedUpR8",
            backedUpR8!!.toPath().normalize().startsWith(
                pathManager.localClasspathStoragePathManager.librariesBackupDir.toPath().normalize()
            ),
        )
        assertTrue(backedUpR8.isFile)
        assertEquals("fake-agp-r8-bytes", backedUpR8.readText())
    }

    @Test
    fun backupKeepsInProjectAgpR8ClasspathInPlace() {
        val projectDir = temporaryFolder.newFolder("project-in-tree")
        val inProjectR8 = File(projectDir, "tools/r8.jar").apply {
            parentFile.mkdirs()
            writeText("in-project-r8")
        }
        val projectInfo = JuggProjectInfo(
            modules = mapOf("app" to ModuleInfo.virtualModule.copy(name = "app")),
            agpR8Classpath = inProjectR8,
        )

        val result = LibrariesBackupHelper(
            pathManager = JuggPathManager(projectDir),
            projectInfo = projectInfo,
            logger = StdLogger("LibrariesBackupHelperTest"),
        ).backup()

        assertEquals(inProjectR8, result.agpR8Classpath)
    }
}
