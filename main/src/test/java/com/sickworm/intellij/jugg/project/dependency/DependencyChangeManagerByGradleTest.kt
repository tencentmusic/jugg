package com.sickworm.intellij.jugg.project.dependency

import com.intellij.openapi.diagnostic.Logger
import com.sickworm.intellij.jugg.project.info.JuggProjectInfo
import com.sickworm.intellij.jugg.project.info.LibraryDependency
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class DependencyChangeManagerByGradleTest {

    @Test
    fun `apply dependency decision should update change status`() {
        val manager = DependencyChangeManagerByGradle(Logger.getInstance("DependencyChangeManagerByGradleTest"))
        val diffResult = DependencyDiffResultSet.createEmpty()

        manager.applyDependencyChangeDecision(diffResult, true)

        assertEquals(IDependencyChangeManager.ChangeStatus.INCREMENTAL_COMPILE, manager.changeStatus)
        assertFalse(manager.isNeedCompilation)
    }

    @Test
    fun `negative dependency decision should fallback to rebuild when build file changed`() {
        val manager = DependencyChangeManagerByGradle(Logger.getInstance("DependencyChangeManagerByGradleTest"))
        manager.onUpdateChangedBuildFiles(listOf(File("build.gradle")))

        manager.applyDependencyChangeDecision(DependencyDiffResultSet.createEmpty(), false)

        assertEquals(IDependencyChangeManager.ChangeStatus.REBUILD, manager.changeStatus)
    }

    @Test
    fun `negative decision without build file changes returns to NO_CHANGE and empty build file update clears status`() {
        val manager = DependencyChangeManagerByGradle(Logger.getInstance("DependencyChangeManagerByGradleTest"))

        manager.onConfirmIncrementalCompile(false)
        assertEquals(IDependencyChangeManager.ChangeStatus.NO_CHANGE, manager.changeStatus)

        manager.onUpdateChangedBuildFiles(listOf(File("build.gradle")))
        assertEquals(IDependencyChangeManager.ChangeStatus.CHANGED_NOT_SYNCED, manager.changeStatus)

        manager.onUpdateChangedBuildFiles(emptyList())
        assertEquals(IDependencyChangeManager.ChangeStatus.NO_CHANGE, manager.changeStatus)
    }

    @Test
    fun `isNeedCompilation and onEndBuilding handle success, cancellation, and build failure transitions`() {
        val manager = DependencyChangeManagerByGradle(Logger.getInstance("DependencyChangeManagerByGradleTest"))
        val emptyInfo = JuggProjectInfo(emptyMap(), agpR8Classpath = null)
        val nonEmptyDiff = DependencyDiffResult(
            currentBuildDependencies = emptyInfo,
            lastBuildDependencies = emptyInfo,
            addedLibraries = listOf(
                UpdatedLibraryDependency(
                    LibraryDependencySet("com.example:lib", listOf(LibraryDependency("com.example:lib:1.0", File("lib.jar"), 0L, 0L, null))),
                    null,
                ),
            ),
            removedLibraries = emptyList(),
            updatedLibraries = emptyList(),
        )
        val diffSet = DependencyDiffResultSet(nonEmptyDiff, nonEmptyDiff)

        manager.onUpdateChangedBuildFiles(listOf(File("app/build.gradle")))
        manager.applyDependencyChangeDecision(diffSet, true)
        assertTrue(manager.isNeedCompilation)

        // Failure keeps current status and diff.
        manager.onEndBuilding(isSuccess = false, isCancelled = false)
        assertEquals(IDependencyChangeManager.ChangeStatus.INCREMENTAL_COMPILE, manager.changeStatus)
        assertTrue(manager.isNeedCompilation)

        // Cancellation with build file changed restores CHANGED_NOT_SYNCED.
        manager.onEndBuilding(isSuccess = false, isCancelled = true)
        assertEquals(IDependencyChangeManager.ChangeStatus.CHANGED_NOT_SYNCED, manager.changeStatus)
        assertFalse(manager.isNeedCompilation)

        // Success resets status, diff, and build-changed flag.
        manager.applyDependencyChangeDecision(diffSet, true)
        assertTrue(manager.isNeedCompilation)
        manager.onEndBuilding(isSuccess = true, isCancelled = false)
        assertEquals(IDependencyChangeManager.ChangeStatus.NO_CHANGE, manager.changeStatus)
        assertFalse(manager.isNeedCompilation)

        // Cancellation without build file changed returns NO_CHANGE.
        manager.applyDependencyChangeDecision(diffSet, true)
        manager.onEndBuilding(isSuccess = false, isCancelled = true)
        assertEquals(IDependencyChangeManager.ChangeStatus.NO_CHANGE, manager.changeStatus)
    }
}
