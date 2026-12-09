package com.sickworm.intellij.jugg.gradle.script

import com.sickworm.intellij.jugg.gradle.compile.LocalGradleCompileClient
import com.sickworm.intellij.jugg.project.info.JuggProjectInfo
import com.sickworm.intellij.jugg.project.info.LibraryDependency
import com.sickworm.intellij.jugg.project.info.ModuleBuildPathInfo
import com.sickworm.intellij.jugg.project.info.ModuleInfo
import com.sickworm.intellij.jugg.project.runtime.JuggPathManager
import org.gradle.api.Project
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import java.io.File

class GradleDependencyDifferTest {

    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun `missing last or full project info exits cleanly without writing diff outputs`() {
        val projectDir = folder.newFolder("missing-info")
        val pathManager = JuggPathManager(projectDir)
        val project = mockProject(projectDir, emptyMap())

        GradleDependencyDiffer(project, JuggProjectInfo(emptyMap(), agpR8Classpath = null)).outputDiffToDir()

        assertFalse(pathManager.remoteDiffResultFile.exists())
        assertFalse(pathManager.remoteDiffResultWithFullFile.exists())

        // Write tmp project_infos_1.json (last exists for order=1) while full baseline file is still missing.
        val tmp1 = File(pathManager.tmpGradleProjectInfo, "project_infos_1.json")
        ProjectInfoSerializerInGradle(tmp1).save(JuggProjectInfo(emptyMap(), agpR8Classpath = null))
        val projectOrder1 = mockProject(
            projectDir,
            mapOf(GradleProjectInfoReaderManager.PARAM_INC_DEPLOY_TIMES to "1"),
        )
        GradleDependencyDiffer(projectOrder1, JuggProjectInfo(emptyMap(), agpR8Classpath = null)).outputDiffToDir()

        assertFalse(pathManager.remoteDiffResultFile.exists())
        assertFalse(pathManager.remoteDiffResultWithFullFile.exists())
    }

    @Test
    fun `outputDiffToDir copies changed AAR jars with sibling assets and jni, rewrites relative paths, ignores Unknown modules, and tracks incDeployTimes`() {
        val projectDir = folder.newFolder("diff-project")
        val pathManager = JuggPathManager(projectDir)

        val gradleCache = File(folder.root, ".gradle/caches/transforms-3/.hidden/libA")
        val v1Dir = File(gradleCache, "v1").apply { mkdirs() }
        val v2Dir = File(gradleCache, "v2").apply { mkdirs() }
        val v1Jar = File(v1Dir, "classes.jar").apply { writeText("v1-jar") }
        val v2Jar = File(v2Dir, "classes.jar").apply { writeText("v2-jar") }
        File(v2Dir, "assets/config.txt").apply { parentFile.mkdirs(); writeText("asset-v2") }
        File(v2Dir, "jni/arm64-v8a/libfoo.so").apply { parentFile.mkdirs(); writeText("so-v2") }

        val ignoredJar = File(folder.root, ".gradle/caches/ignored/extra.jar").apply {
            parentFile.mkdirs()
            writeText("ignored")
        }

        val appRoot = File(projectDir, "app").apply { mkdirs() }
        val unknownRoot = File(projectDir, "unconfigured").apply { mkdirs() }

        val fullInfo = JuggProjectInfo(
            modules = mapOf(
                "app" to moduleInfo("app", projectDir, appRoot, ModuleInfo.Type.Application, listOf(LibraryDependency("com.example:lib:1.0", v1Jar))),
                "unconfigured" to moduleInfo("unconfigured", projectDir, unknownRoot, ModuleInfo.Type.Unknown, emptyList()),
            ),
            agpR8Classpath = null,
        )
        ProjectInfoSerializerInGradle(pathManager.gradleProjectInfoFile).save(fullInfo)

        val currentInfo = JuggProjectInfo(
            modules = mapOf(
                "app" to moduleInfo("app", projectDir, appRoot, ModuleInfo.Type.Application, listOf(LibraryDependency("com.example:lib:2.0", v2Jar))),
                "unconfigured" to moduleInfo("unconfigured", projectDir, unknownRoot, ModuleInfo.Type.Library, listOf(LibraryDependency("com.example:ignored:1.0", ignoredJar))),
            ),
            agpR8Classpath = null,
        )

        // incDeployTimes=2 when project_infos_2.json and project_infos_1.json don't exist must fall back to gradleProjectInfoFile
        // and write project_infos_3.json.
        val project = mockProject(
            projectDir,
            mapOf(GradleProjectInfoReaderManager.PARAM_INC_DEPLOY_TIMES to "2"),
        )
        GradleDependencyDiffer(project, currentInfo).outputDiffToDir()

        assertTrue(pathManager.remoteDiffResultFile.exists())
        assertTrue(pathManager.remoteDiffResultWithFullFile.exists())
        assertTrue(File(pathManager.tmpGradleProjectInfo, "project_infos_3.json").exists())

        val parsed = LocalGradleCompileClient.parseDiffSet(pathManager, mock())
        assertNotNull(parsed)
        val diff = parsed!!.diffResult
        assertTrue("currentBuildDependencies should be cleared to keep diff compact", diff.currentBuildDependencies.modules.isEmpty())
        assertTrue("lastBuildDependencies should be cleared to keep diff compact", diff.lastBuildDependencies.modules.isEmpty())
        assertEquals(1, diff.updatedLibraries.size)
        assertTrue("Unknown module from fullProjectInfo should be ignored", diff.addedLibraries.isEmpty())

        val copiedJar = diff.updatedLibraries.single().dependency!!.libraries.single().file
        assertTrue("Copied jar should exist inside remoteDiffLibraryDir: $copiedJar", copiedJar.exists())
        assertFalse("Hidden segment '/.' must be sanitized", copiedJar.path.contains("/."))
        assertTrue(File(copiedJar.parentFile, "assets/config.txt").exists())
        assertTrue(File(copiedJar.parentFile, "jni/arm64-v8a/libfoo.so").exists())
    }

    @Test
    fun `negative or absent incDeployTimes skips writing next tmp project info and deleteTmpProjectInfos cleans directory`() {
        val projectDir = folder.newFolder("neg-order")
        val pathManager = JuggPathManager(projectDir)
        val appRoot = File(projectDir, "app").apply { mkdirs() }
        val baseInfo = JuggProjectInfo(
            modules = mapOf("app" to moduleInfo("app", projectDir, appRoot, ModuleInfo.Type.Application, emptyList())),
            agpR8Classpath = null,
        )
        ProjectInfoSerializerInGradle(pathManager.gradleProjectInfoFile).save(baseInfo)

        val negativeProject = mockProject(
            projectDir,
            mapOf(GradleProjectInfoReaderManager.PARAM_INC_DEPLOY_TIMES to "-1"),
        )
        val differ = GradleDependencyDiffer(negativeProject, baseInfo)
        differ.outputDiffToDir()

        assertTrue(pathManager.remoteDiffResultFile.exists())
        assertFalse(File(pathManager.tmpGradleProjectInfo, "project_infos_0.json").exists())

        File(pathManager.tmpGradleProjectInfo, "stale.json").apply { parentFile.mkdirs(); writeText("{}") }
        differ.deleteTmpProjectInfos()
        assertFalse(pathManager.tmpGradleProjectInfo.exists())
    }

    private fun mockProject(projectDir: File, props: Map<String, Any?>): Project {
        val project = mock<Project>()
        whenever(project.projectDir).thenReturn(projectDir)
        whenever(project.properties).thenReturn(props)
        return project
    }

    private fun moduleInfo(
        name: String,
        projectRoot: File,
        moduleRoot: File,
        type: ModuleInfo.Type,
        libraries: List<LibraryDependency>,
    ): ModuleInfo {
        return ModuleInfo.virtualModule.copy(
            name = name,
            moduleType = type,
            moduleRootDir = moduleRoot,
            projectRootDir = projectRoot,
            buildVariant = "debug",
            buildPathInfo = ModuleBuildPathInfo(projectRoot, moduleRoot, "debug", buildDirRelativePath = ""),
            libraryDependencies = libraries,
        )
    }
}
