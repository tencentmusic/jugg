package com.sickworm.intellij.jugg.compiler

import com.intellij.openapi.diagnostic.Logger
import com.sickworm.intellij.jugg.apk.ApkFileModifier
import com.sickworm.intellij.jugg.apk.ApkInfo
import com.sickworm.intellij.jugg.compiler.context.CompileContextManager
import com.sickworm.intellij.jugg.deploy.DeployFileManager
import com.sickworm.intellij.jugg.deploy.IDeployHistoryManager
import com.sickworm.intellij.jugg.ide.logic.IJuggConfigurationRunner
import com.sickworm.intellij.jugg.mock.TestGlobal
import com.sickworm.intellij.jugg.project.change.ChangedFile
import com.sickworm.intellij.jugg.project.change.FileChangeManager
import com.sickworm.intellij.jugg.project.info.JuggProjectInfo
import com.sickworm.intellij.jugg.project.info.ModuleInfo
import com.sickworm.intellij.jugg.project.info.SigningConfig
import com.sickworm.intellij.jugg.project.runtime.JuggPathManager
import com.sickworm.intellij.jugg.project.runtime.TaskRunnerManager
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mockito.Mockito.mockConstruction
import org.mockito.kotlin.any
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** L1 tests for shared incremental APK export validation and execution. */
class IncrementalApkExporterTest {

    @get:Rule
    val folder = TemporaryFolder()

    private val logger = mock<Logger>()

    @Test
    fun `validateFast checks in-memory compiling and uncompiled files without reading baseline history`() {
        val projectDir = folder.newFolder("proj_fast")
        val sourceFile = File(projectDir, "app/src/main/java/Main.kt").apply {
            parentFile.mkdirs()
            writeText("class Main")
        }
        val fixture = Fixture(projectDir).apply { hasFullCompiled = false }

        fixture.compiling = true
        val compilingFailure = fixture.exporter.validateFast()
        assertIs<ExportApkOutcome.Failure>(compilingFailure)
        assertEquals(ExportApkFailureKind.COMPILING, compilingFailure.kind)

        fixture.compiling = false
        fixture.deployFileManager.addChangedFile(listOf(ChangedFile(CompileFile.Type.Kotlin, sourceFile, projectDir, ModuleInfo.virtualModule)))
        val uncompiledFailure = fixture.exporter.validateFast()
        assertIs<ExportApkOutcome.Failure>(uncompiledFailure)
        assertEquals(ExportApkFailureKind.UNCOMPILED_FILES, uncompiledFailure.kind)
        assertEquals(listOf(sourceFile), uncompiledFailure.uncompiledFiles)
        assertTrue(uncompiledFailure.reason.contains("Not all files are compiled"))

        fixture.deployFileManager.removeChangedFile(listOf(sourceFile))
        assertNull(fixture.exporter.validateFast())
        assertEquals(0, fixture.hasFullCompiledReads)
    }

    @Test
    fun `exportLocked refreshes changed files and rejects uncompiled files`() {
        val projectDir = folder.newFolder("proj_refresh")
        val baseApk = createMinimalApk(projectDir, "app-debug.apk")
        val dirtySource = File(projectDir, "app/src/main/java/Dirty.kt").apply {
            parentFile.mkdirs()
            writeText("class Dirty")
        }
        val fixture = Fixture(projectDir, listOf(ApkInfo(baseApk, "com.example.app"))).apply {
            onRefresh = {
                deployFileManager.addChangedFile(
                    listOf(ChangedFile(CompileFile.Type.Kotlin, dirtySource, projectDir, ModuleInfo.virtualModule))
                )
            }
        }

        val outcome = fixture.exporter.exportLocked(File(projectDir, "out"))

        assertIs<ExportApkOutcome.Failure>(outcome)
        assertEquals(ExportApkFailureKind.UNCOMPILED_FILES, outcome.kind)
        assertEquals(listOf(dirtySource), outcome.uncompiledFiles)
        verify(fixture.fileChangeManager).refreshChangedFiles()
    }

    @Test
    fun `exportLocked rejects compiling, missing baseline, missing base APK file, and file outputDir`() {
        val projectDir = folder.newFolder("proj_missing")
        val fixture = Fixture(projectDir)

        fixture.compiling = true
        val compiling = fixture.exporter.exportLocked(File(projectDir, "out"))
        assertIs<ExportApkOutcome.Failure>(compiling)
        assertEquals(ExportApkFailureKind.COMPILING, compiling.kind)

        fixture.compiling = false
        fixture.hasFullCompiled = false
        val noBaseline = fixture.exporter.exportLocked(File(projectDir, "out"))
        assertIs<ExportApkOutcome.Failure>(noBaseline)
        assertEquals(ExportApkFailureKind.NO_BASELINE, noBaseline.kind)

        val missingApk = File(projectDir, "deleted-debug.apk")
        fixture.hasFullCompiled = true
        fixture.apkInfos = listOf(ApkInfo(missingApk, "com.example.app"))
        val missingApkOutcome = fixture.exporter.exportLocked(File(projectDir, "out"))
        assertIs<ExportApkOutcome.Failure>(missingApkOutcome)
        assertEquals(ExportApkFailureKind.BASE_APK_MISSING, missingApkOutcome.kind)

        val realApk = createMinimalApk(projectDir, "real-debug.apk")
        fixture.apkInfos = listOf(ApkInfo(realApk, "com.example.app"))
        val existingFile = File(projectDir, "not_a_dir.txt").apply { writeText("x") }
        val invalidDirOutcome = fixture.exporter.exportLocked(existingFile)
        assertIs<ExportApkOutcome.Failure>(invalidDirOutcome)
        assertEquals(ExportApkFailureKind.INVALID_OUTPUT_DIR, invalidDirOutcome.kind)
    }

    @Test
    fun `exportLocked creates outputDir, deduplicates shadowed deployed outputs, forwards custom sign script, and publishes APK`() {
        val projectDir = folder.newFolder("proj_ok")
        val baseApk = createMinimalApk(projectDir, "app-debug.apk")
        val outDir = File(projectDir, "nested/export_dir")
        val fixture = Fixture(projectDir, listOf(ApkInfo(baseApk, "com.example.app")))

        val deployedBaseDir = File(projectDir, "deployed_base").apply { mkdirs() }
        val stagingBaseDir = File(projectDir, "staging_base").apply { mkdirs() }
        val oldDex = File(deployedBaseDir, "com/example/Foo.dex").apply {
            parentFile.mkdirs()
            writeBytes("old-dex".toByteArray())
        }
        val keptDeployedAsset = File(deployedBaseDir, "assets/kept.txt").apply {
            parentFile.mkdirs()
            writeBytes("kept".toByteArray())
        }
        val newDex = File(stagingBaseDir, "com/example/Foo.dex").apply {
            parentFile.mkdirs()
            writeBytes("new-dex".toByteArray())
        }
        fixture.deployFileManager.replaceDeployedFilesForTest(
            listOf(
                CompileOutput(CompileOutput.Type.Dex, oldDex, deployedBaseDir, apkPath = null),
                CompileOutput(CompileOutput.Type.Asset, keptDeployedAsset, deployedBaseDir, apkPath = baseApk.path),
            )
        )
        fixture.deployFileManager.addStagingFiles(
            listOf(
                CompileOutput(CompileOutput.Type.Dex, newDex, stagingBaseDir, apkPath = baseApk.path),
            )
        )

        val addedEntries = mutableMapOf<String, ByteArray>()
        var signRunnerPresent = false

        mockConstruction(ApkFileModifier::class.java) { modifier, mockContext ->
            signRunnerPresent = mockContext.arguments()[5] != null
            whenever(modifier.addFile(any(), any<ByteArray>())).thenAnswer { invocation ->
                addedEntries[invocation.getArgument(0)] = invocation.getArgument(1)
                modifier
            }
            whenever(modifier.insertAndResign(false)).thenAnswer { Unit }
        }.use {
            val outcome = fixture.exporter.exportLocked(outDir, customApkSignScript = "./scripts/sign.sh")

            assertIs<ExportApkOutcome.Success>(outcome)
            assertEquals(outDir.canonicalFile, outcome.outputDir.canonicalFile)
            val expectedApk = File(outDir, "jugg_inc_app-debug.apk")
            assertEquals(listOf(expectedApk), outcome.apkFiles)
            assertTrue(expectedApk.isFile)
            assertEquals(2, outcome.incrementalItemCount)
            assertTrue(signRunnerPresent)
            assertEquals("new-dex", String(addedEntries.getValue("${IncrementalDeployHelper.INCREMENTAL_DATA_PATH}com.example.Foo.dex")))
            assertEquals("kept", String(addedEntries.getValue("assets/kept.txt")))
        }
    }

    @Test
    fun `exportLocked converts unexpected output read exceptions into EXPORT_FAILED outcome`() {
        val projectDir = folder.newFolder("proj_read_error")
        val baseApk = createMinimalApk(projectDir, "app-debug.apk")
        val fixture = Fixture(projectDir, listOf(ApkInfo(baseApk, "com.example.app")))
        val missingStagedFile = File(projectDir, "staging/com/example/Missing.dex")
        fixture.deployFileManager.addStagingFiles(
            listOf(CompileOutput(CompileOutput.Type.Dex, missingStagedFile, File(projectDir, "staging"), apkPath = baseApk.path))
        )

        val outcome = fixture.exporter.exportLocked(File(projectDir, "out"))

        assertIs<ExportApkOutcome.Failure>(outcome)
        assertEquals(ExportApkFailureKind.EXPORT_FAILED, outcome.kind)
        assertTrue(outcome.reason.isNotBlank())
    }

    private fun createMinimalApk(dir: File, name: String): File {
        val apk = File(dir, name)
        ZipOutputStream(apk.outputStream()).use { zos ->
            zos.putNextEntry(ZipEntry("AndroidManifest.xml"))
            zos.write("manifest".toByteArray())
            zos.closeEntry()
        }
        return apk
    }

    private inner class Fixture(
        projectDir: File,
        initialApkInfos: List<ApkInfo> = emptyList(),
    ) {
        val pathManager = JuggPathManager(projectDir)
        val deployFileManager = DeployFileManager(pathManager, mock<TaskRunnerManager>(), logger)
        val deployHistoryManager = mock<IDeployHistoryManager>()
        val compileContextManager = mock<CompileContextManager>()
        val configurationRunner = mock<IJuggConfigurationRunner>()
        val fileChangeManager = mock<FileChangeManager>()
        private val context = mock<ICompileContext>()

        var apkInfos: List<ApkInfo> = initialApkInfos
        var compiling: Boolean = false
        var hasFullCompiled: Boolean = true
        var hasFullCompiledReads: Int = 0
        var onRefresh: () -> Unit = {}

        init {
            whenever(configurationRunner.isCompiling).thenAnswer { compiling }
            whenever(fileChangeManager.refreshChangedFiles()).thenAnswer { onRefresh() }
            whenever(deployHistoryManager.hasBeenFullCompiled).thenAnswer {
                hasFullCompiledReads++
                hasFullCompiled
            }
            whenever(compileContextManager.getProjectInfoOrNull()).thenAnswer {
                if (hasFullCompiled) JuggProjectInfo(emptyMap(), null) else null
            }
            whenever(compileContextManager.compileContext).thenReturn(context)
            whenever(context.apkInfos).thenAnswer { apkInfos }
            whenever(context.packageName).thenReturn("com.example.app")
            whenever(context.projectDir).thenReturn(projectDir)
            whenever(context.androidHome).thenReturn(TestGlobal.androidHome)
            whenever(context.cmdCompileEnv).thenReturn(emptyList())
            whenever(context.getSigningConfig(any())).thenReturn(null as SigningConfig?)
        }

        val exporter = IncrementalApkExporter(
            pathManager = pathManager,
            deployFileManager = deployFileManager,
            deployHistoryManager = deployHistoryManager,
            compileContextManager = compileContextManager,
            juggConfigurationRunner = configurationRunner,
            fileChangeManager = fileChangeManager,
            logger = logger,
        )
    }
}
