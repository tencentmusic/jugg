package com.sickworm.intellij.jugg.project.change

import com.sickworm.intellij.jugg.compiler.CompileFile
import com.sickworm.intellij.jugg.compiler.ICompileContext
import com.sickworm.intellij.jugg.mock.TestGlobal
import com.sickworm.intellij.jugg.project.info.ModuleInfo
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mockito.kotlin.mock
import kotlin.test.assertEquals

class FileChangesHandlerSourceRootsTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun `filters undeclared sibling directories and preserves declared source roots`() {
        TestGlobal.init()
        val projectRoot = temporaryFolder.root
        val moduleRoot = temporaryFolder.newFolder("app")
        val mainRoot = temporaryFolder.newFolder("app", "src")
        val hostRoot = temporaryFolder.newFolder("app", "src_host")
        temporaryFolder.newFolder("app", "src_test", "unit")
        val module = ModuleInfo.virtualModule.copy(
            projectRootDir = projectRoot,
            moduleRootDir = moduleRoot,
            sourceDirs = listOf(mainRoot, hostRoot),
        )
        val context = mock<ICompileContext> { on { modules }.thenReturn(mapOf(module.name to module)) }
        val handler = FileChangesHandler(projectRoot, projectRoot.resolve("build/jugg"), mock())
        handler.init(context)
        val mainFile = temporaryFolder.newFile("app/src/Main.kt")
        val hostFile = temporaryFolder.newFile("app/src_host/Host.java")
        val testFile = temporaryFolder.newFile("app/src_test/unit/HostTest.kt")

        val changed = handler.filter(listOf(mainFile, hostFile, testFile))

        assertEquals(listOf(
            ChangedFile(CompileFile.Type.Kotlin, mainFile, mainRoot, module),
            ChangedFile(CompileFile.Type.Java, hostFile, hostRoot, module),
        ), changed)
    }

    @Test
    fun `detects nested resource and asset roots inside source dirs without sibling prefix collisions`() {
        TestGlobal.init()
        val projectRoot = temporaryFolder.root
        val moduleRoot = temporaryFolder.newFolder("ui", "impl")
        val javaRoot = temporaryFolder.newFolder("ui", "impl", "src", "main", "java")
        val nestedResRoot = temporaryFolder.newFolder("ui", "impl", "src", "main", "java", "pkg", "dialog", "res")
        val nestedLayoutDir = temporaryFolder.newFolder("ui", "impl", "src", "main", "java", "pkg", "dialog", "res", "layout")
        val siblingResponseDir = temporaryFolder.newFolder("ui", "impl", "src", "main", "java", "pkg", "dialog", "response")
        val nestedAssetsRoot = temporaryFolder.newFolder("ui", "impl", "src", "main", "java", "pkg", "dialog", "assets")
        val mainResRoot = temporaryFolder.newFolder("ui", "impl", "src", "main", "res")
        val mainResLayoutDir = temporaryFolder.newFolder("ui", "impl", "src", "main", "res", "layout")
        val undeclaredResSiblingDir = temporaryFolder.newFolder("ui", "impl", "src", "main", "res_backup", "layout")
        val mainAssetsRoot = temporaryFolder.newFolder("ui", "impl", "src", "main", "assets")
        val undeclaredAssetsSiblingDir = temporaryFolder.newFolder("ui", "impl", "src", "main", "assets_backup")

        val module = ModuleInfo.virtualModule.copy(
            name = "ui.impl",
            projectRootDir = projectRoot,
            moduleRootDir = moduleRoot,
            sourceDirs = listOf(javaRoot),
            resourceDirs = listOf(mainResRoot, nestedResRoot),
            assetsDirs = listOf(mainAssetsRoot, nestedAssetsRoot),
        )
        val context = mock<ICompileContext> { on { modules }.thenReturn(mapOf(module.name to module)) }
        val handler = FileChangesHandler(projectRoot, projectRoot.resolve("build/jugg"), mock())
        handler.init(context)

        val nestedLayoutXml = nestedLayoutDir.resolve("dialog_backup.xml").apply { createNewFile() }
        val nestedResDsStore = nestedResRoot.resolve(".DS_Store").apply { createNewFile() }
        val nestedAssetJson = nestedAssetsRoot.resolve("config.json").apply { createNewFile() }
        val siblingResponseKt = siblingResponseDir.resolve("ApiResponse.kt").apply { createNewFile() }
        val ignoredNotesTxt = javaRoot.resolve("notes.txt").apply { createNewFile() }
        val mainLayoutXml = mainResLayoutDir.resolve("activity_main.xml").apply { createNewFile() }
        val undeclaredResXml = undeclaredResSiblingDir.resolve("stale.xml").apply { createNewFile() }
        val mainAssetTxt = mainAssetsRoot.resolve("readme.txt").apply { createNewFile() }
        val undeclaredAssetTxt = undeclaredAssetsSiblingDir.resolve("stale.txt").apply { createNewFile() }

        val changed = handler.filter(listOf(
            nestedLayoutXml,
            nestedResDsStore,
            nestedAssetJson,
            siblingResponseKt,
            ignoredNotesTxt,
            mainLayoutXml,
            undeclaredResXml,
            mainAssetTxt,
            undeclaredAssetTxt,
        ))

        assertEquals(listOf(
            ChangedFile(CompileFile.Type.Resource, nestedLayoutXml, nestedResRoot, module),
            ChangedFile(CompileFile.Type.Asset, nestedAssetJson, nestedAssetsRoot, module),
            ChangedFile(CompileFile.Type.Kotlin, siblingResponseKt, javaRoot, module),
            ChangedFile(CompileFile.Type.Resource, mainLayoutXml, mainResRoot, module),
            ChangedFile(CompileFile.Type.Asset, mainAssetTxt, mainAssetsRoot, module),
        ), changed)
    }

    @Test
    fun `keeps kotlin and java files as sources when a directory is both source and resource root`() {
        TestGlobal.init()
        val projectRoot = temporaryFolder.root
        val moduleRoot = temporaryFolder.newFolder("shared")
        val sharedRoot = temporaryFolder.newFolder("shared", "src")
        val layoutDir = temporaryFolder.newFolder("shared", "src", "layout")
        val module = ModuleInfo.virtualModule.copy(
            name = "shared",
            projectRootDir = projectRoot,
            moduleRootDir = moduleRoot,
            sourceDirs = listOf(sharedRoot),
            resourceDirs = listOf(sharedRoot),
        )
        val context = mock<ICompileContext> { on { modules }.thenReturn(mapOf(module.name to module)) }
        val handler = FileChangesHandler(projectRoot, projectRoot.resolve("build/jugg"), mock())
        handler.init(context)

        val kotlinFile = sharedRoot.resolve("Main.kt").apply { createNewFile() }
        val xmlFile = layoutDir.resolve("view.xml").apply { createNewFile() }

        val changed = handler.filter(listOf(kotlinFile, xmlFile))

        assertEquals(listOf(
            ChangedFile(CompileFile.Type.Kotlin, kotlinFile, sharedRoot, module),
            ChangedFile(CompileFile.Type.Resource, xmlFile, sharedRoot, module),
        ), changed)
    }
}
