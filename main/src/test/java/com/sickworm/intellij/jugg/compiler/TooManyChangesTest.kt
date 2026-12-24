package com.sickworm.intellij.jugg.compiler

import com.sickworm.intellij.jugg.mock.SettingsFileRule
import org.junit.Rule
import com.sickworm.intellij.jugg.ide.bean.JuggSettings
import com.sickworm.intellij.jugg.project.change.ChangedFile
import com.sickworm.intellij.jugg.project.info.ModuleInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test
import java.io.File

class TooManyChangesTest {
    @get:Rule
    val settingsFileRule = SettingsFileRule()

    @get:Rule val temporary = org.junit.rules.TemporaryFolder()

    @Test
    fun evaluate_sameModuleJavaAndKotlin_showsOneModule() {
        val module = ModuleInfo.virtualModule
        val javaFile = ChangedFile(CompileFile.Type.Java, File("/tmp/A.java"), File("/tmp"), module)
        val kotlinFile = ChangedFile(CompileFile.Type.Kotlin, File("/tmp/A.kt"), File("/tmp"), module)
        val original = JuggSettings.maxCompileSourceModules
        JuggSettings.maxCompileSourceModules = 1
        try {
            val info = TooManyChanges.evaluate(listOf(javaFile, kotlinFile))
            assertNotNull(info)
            assertEquals(1, info!!.moduleCount)
            assertEquals(1, info.javaFileCount)
            assertEquals(1, info.kotlinFileCount)
            assertEquals(listOf(module.name to 2), info.topModules)
        } finally {
            JuggSettings.maxCompileSourceModules = original
        }
    }

    @Test
    fun evaluate_collectsTopModulesSortedBySourceFileCountAndPrefersGradleModuleName() {
        val modSmall = ModuleInfo.virtualModule.copy(name = "small_ide", gradleModuleName = ":core:small")
        val modLarge = ModuleInfo.virtualModule.copy(name = "large_ide", gradleModuleName = ":feature:large")
        val modTie = ModuleInfo.virtualModule.copy(name = "a_tie", gradleModuleName = null)
        val files = listOf(
            ChangedFile(CompileFile.Type.Kotlin, File("/tmp/S1.kt"), File("/tmp"), modSmall),
            ChangedFile(CompileFile.Type.Kotlin, File("/tmp/L1.kt"), File("/tmp"), modLarge),
            ChangedFile(CompileFile.Type.Java, File("/tmp/L2.java"), File("/tmp"), modLarge),
            ChangedFile(CompileFile.Type.Kotlin, File("/tmp/L3.kt"), File("/tmp"), modLarge),
            ChangedFile(CompileFile.Type.Java, File("/tmp/T1.java"), File("/tmp"), modTie),
            // Non-source changes must not be counted in source module breakdown.
            ChangedFile(CompileFile.Type.Resource, File("/tmp/res.xml"), File("/tmp"), modSmall),
        )
        val original = JuggSettings.maxCompileSourceFilePoints
        JuggSettings.maxCompileSourceFilePoints = 1
        try {
            val info = TooManyChanges.evaluate(files)
            assertNotNull(info)
            assertEquals(3, info!!.moduleCount)
            assertEquals(2, info.javaFileCount)
            assertEquals(3, info.kotlinFileCount)
            assertEquals(
                listOf(
                    ":feature:large" to 3,
                    ":core:small" to 1,
                    "a_tie" to 1,
                ),
                info.topModules,
            )
        } finally {
            JuggSettings.maxCompileSourceFilePoints = original
        }
    }
}
