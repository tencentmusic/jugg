package com.sickworm.intellij.jugg.project.dependency

import com.intellij.openapi.diagnostic.Logger
import com.sickworm.intellij.jugg.compiler.CompileFile
import com.sickworm.intellij.jugg.compiler.oldJar
import com.sickworm.intellij.jugg.compiler.oldManifest
import com.sickworm.intellij.jugg.compiler.oldRes
import com.sickworm.intellij.jugg.compiler.rPackageName
import com.sickworm.intellij.jugg.project.info.JuggProjectInfo
import com.sickworm.intellij.jugg.project.info.LibraryDependency
import com.sickworm.intellij.jugg.project.info.ModuleInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mockito.kotlin.mock
import java.io.File

class DependencyDiffResultHelperTest {

    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun `updated AAR attaches oldJar from diffResultWithFull, resolves rPackageName, and guesses assets and jni once`() {
        val oldDir = File(folder.newFolder("aar-v1"), "transformed").apply { mkdirs() }
        val newDir = File(folder.newFolder("aar-v2"), "transformed").apply { mkdirs() }
        val fullDir = File(folder.newFolder("aar-v0"), "transformed").apply { mkdirs() }

        val fullJar = File(fullDir, "classes.jar").apply { writeText("v0") }
        val oldJar = File(oldDir, "classes.jar").apply { writeText("v1") }
        val oldManifest = File(oldDir, "AndroidManifest.xml").apply { writeText("<manifest package=\"com.old\"/>") }
        val oldRes = File(oldDir, "res").apply { mkdirs() }
        val oldAssets = File(oldDir, "assets").apply { mkdirs(); File(this, "a.txt").writeText("old") }
        val oldJni = File(oldDir, "jni").apply { mkdirs(); File(this, "liba.so").writeText("old") }

        val newJar = File(newDir, "classes.jar").apply { writeText("v2") }
        val newManifest = File(newDir, "AndroidManifest.xml").apply { writeText("<manifest package=\"com.manifest\"/>") }
        val newRes = File(newDir, "res").apply { mkdirs() }
        val newAssets = File(newDir, "assets").apply { mkdirs(); File(this, "a.txt").writeText("new") }
        val newJni = File(newDir, "jni").apply { mkdirs(); File(this, "liba.so").writeText("new") }

        val libName = "com.example:widget"
        val newSet = LibraryDependencySet(
            declaration = "$libName:2.0",
            libraries = listOf(
                LibraryDependency("$libName:2.0", newJar, 1L, 2L, rPackageName = "com.symbol"),
                LibraryDependency("$libName:2.0", newManifest, 1L, 2L, rPackageName = null),
                LibraryDependency("$libName:2.0", newRes, 1L, 2L, rPackageName = null),
            ),
        )
        val oldSet = LibraryDependencySet(
            declaration = "$libName:1.0",
            libraries = listOf(
                LibraryDependency("$libName:1.0", oldJar),
                LibraryDependency("$libName:1.0", oldManifest),
                LibraryDependency("$libName:1.0", oldRes),
            ),
        )
        val fullSet = LibraryDependencySet(
            declaration = "$libName:0.9",
            libraries = listOf(LibraryDependency("$libName:0.9", fullJar)),
        )

        val emptyInfo = JuggProjectInfo(emptyMap(), agpR8Classpath = null)
        val diffResult = DependencyDiffResult(
            currentBuildDependencies = emptyInfo,
            lastBuildDependencies = emptyInfo,
            addedLibraries = emptyList(),
            removedLibraries = emptyList(),
            updatedLibraries = listOf(UpdatedLibraryDependency(newSet, oldSet)),
        )
        val diffWithFull = DependencyDiffResult(
            currentBuildDependencies = emptyInfo,
            lastBuildDependencies = emptyInfo,
            addedLibraries = emptyList(),
            removedLibraries = emptyList(),
            updatedLibraries = listOf(UpdatedLibraryDependency(newSet, fullSet)),
        )

        val helper = DependencyDiffResultHelper(mock<Logger>(), ModuleInfo.virtualModule, diffResult, diffWithFull)
        val files = helper.getNewLibraryFiles()

        val jarFile = files.single { it.type == CompileFile.Type.Class }
        assertEquals(newJar, jarFile.file)
        assertEquals("oldJar must come from diffResultWithFull", fullJar, jarFile.oldJar)

        val manifestFile = files.single { it.type == CompileFile.Type.AndroidManifest }
        assertEquals(oldManifest, manifestFile.oldManifest)

        val resFile = files.single { it.type == CompileFile.Type.Resource }
        assertEquals(oldRes, resFile.oldRes)
        assertEquals("Symbol R package name takes precedence over manifest", "com.symbol", resFile.rPackageName)

        // Multiple entries share newDir, so guessed assets/ and jni/ must be deduplicated to 1 each.
        val assetFile = files.single { it.type == CompileFile.Type.Asset }
        assertEquals(newAssets, assetFile.file)
        assertEquals(oldAssets, assetFile.oldRes)

        val nativeFile = files.single { it.type == CompileFile.Type.NativeLib }
        assertEquals(newJni, nativeFile.file)
        assertEquals(oldJni, nativeFile.oldRes)
    }

    @Test
    fun `missing or identical oldJar is skipped, empty assets and jni dirs are ignored, and reverted libraries move to removed`() {
        val dir = folder.newFolder("edge")
        val sameJar = File(dir, "same.jar").apply { writeText("same") }
        val newJar = File(dir, "new.jar").apply { writeText("new") }
        val missingOldJar = File(dir, "deleted-old.jar")
        val revertedJar = File(dir, "reverted.jar").apply { writeText("reverted") }
        val removedJar = File(dir, "removed.jar").apply { writeText("removed") }
        val removedRes = File(dir, "removed-res").apply { mkdirs() }
        // Empty sibling dirs should not produce Asset/NativeLib changed files.
        File(dir, "assets").mkdirs()
        File(dir, "jni").mkdirs()

        val emptyInfo = JuggProjectInfo(emptyMap(), agpR8Classpath = null)
        val sameSet = LibraryDependencySet("com.example:same", listOf(LibraryDependency("com.example:same:1.0", sameJar)))
        val missingOldSet = LibraryDependencySet("com.example:missing", listOf(LibraryDependency("com.example:missing:1.0", missingOldJar)))
        val newSet = LibraryDependencySet("com.example:missing", listOf(LibraryDependency("com.example:missing:2.0", newJar)))
        val revertedSet = LibraryDependencySet("com.example:reverted", listOf(LibraryDependency("com.example:reverted:1.0", revertedJar)))
        val removedSet = LibraryDependencySet(
            "com.example:removed",
            listOf(
                LibraryDependency("com.example:removed:1.0", removedJar),
                LibraryDependency("com.example:removed:1.0", removedRes),
            ),
        )

        val diffResult = DependencyDiffResult(
            currentBuildDependencies = emptyInfo,
            lastBuildDependencies = emptyInfo,
            addedLibraries = listOf(UpdatedLibraryDependency(revertedSet, null)),
            removedLibraries = listOf(UpdatedLibraryDependency(null, removedSet)),
            updatedLibraries = listOf(
                UpdatedLibraryDependency(sameSet, sameSet),
                UpdatedLibraryDependency(newSet, missingOldSet),
            ),
        )
        // revertedSet is absent in diffResultWithFull => reverted back to full build baseline.
        val diffWithFull = DependencyDiffResult(
            currentBuildDependencies = emptyInfo,
            lastBuildDependencies = emptyInfo,
            addedLibraries = emptyList(),
            removedLibraries = emptyList(),
            updatedLibraries = listOf(
                UpdatedLibraryDependency(sameSet, sameSet),
                UpdatedLibraryDependency(newSet, missingOldSet),
            ),
        )

        val helper = DependencyDiffResultHelper(mock<Logger>(), ModuleInfo.virtualModule, diffResult, diffWithFull)
        val newFiles = helper.getNewLibraryFiles()
        val removedFiles = helper.getRemovedLibraryFiles()

        assertEquals(setOf(sameJar, newJar), newFiles.map { it.file }.toSet())
        assertTrue(newFiles.none { it.type == CompileFile.Type.Asset || it.type == CompileFile.Type.NativeLib })
        newFiles.forEach { assertNull("Same-path or missing oldJar must not be attached", it.oldJar) }

        // Removed includes removedJar (non-jar removedRes skipped) plus revertedJar.
        assertEquals(setOf(removedJar, revertedJar), removedFiles.map { it.file }.toSet())
    }
}
