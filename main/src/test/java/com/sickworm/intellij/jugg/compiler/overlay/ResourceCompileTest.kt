package com.sickworm.intellij.jugg.compiler.overlay

import com.intellij.openapi.util.Disposer
import com.sickworm.intellij.jugg.aapt2.Aapt2DaemonInvoker
import com.sickworm.intellij.jugg.apk.ApkInfo
import com.sickworm.intellij.jugg.compiler.*
import com.sickworm.intellij.jugg.compiler.overlay.ARSC_FILE_NAME
import com.sickworm.intellij.jugg.compiler.overlay.ArscCompiler
import com.sickworm.intellij.jugg.compiler.overlay.ResourceCompiler
import com.sickworm.intellij.jugg.compiler.overlay.ResourceOverlayCompiler
import com.sickworm.intellij.jugg.mock.*
import org.junit.After
import org.junit.Before
import org.junit.Test
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

open class ResourceCompileTest {

    private val flatFiles = assetsFlatDir.listFilesRecursively()
        .map {
            CompileFile(CompileFile.Type.Flat, it, assetsFlatDir, mockModule)
        }

    private lateinit var resCompiler: ResourceCompiler
    private lateinit var arscCompiler: ArscCompiler
    private lateinit var resourceOverlayCompiler: ResourceOverlayCompiler

    open fun build() {
        clearBuild()
    }

    open fun getContext(): SimpleCompileContext {
        return context
    }

    /**
     * Context of a module whose Gradle DataBinding flag is unknown, so a plain layout is compiled
     * through the ViewBinding base class path instead of the DataBinding trigger path.
     */
    open fun getViewBindingOnlyContext(): SimpleCompileContext {
        val origin = getContext()
        return origin.copy(modules = origin.modules.mapValues { it.value.copy(isUseDataBinding = null) })
    }

    @Before
    fun init() {
        build()
        resourceOverlayCompiler = ResourceOverlayCompiler(getContext(), mockParentDisposable)
        resCompiler = ResourceCompiler(getContext(), mockParentDisposable)
        arscCompiler = ArscCompiler(getContext(), mockParentDisposable)
    }

    @After
    fun release() {
        Disposer.dispose(resourceOverlayCompiler)
        Disposer.dispose(resCompiler)
        Disposer.dispose(arscCompiler)
    }

    @Test
    fun compileResLayout() {
        val file = File(assetsAndroidDir, "app/src/main/res/layout/activity_main.xml")
        val baseDir = File(assetsAndroidDir, "app/src/main/res/")
        compileRes(listOf(file), baseDir)
    }

    @Test
    fun compileResAll() {
        val baseDir = File(assetsAndroidDir, "app/src/main/res/")
        val files = baseDir.listFilesRecursively()
        compileRes(files, baseDir)
    }

    private fun compileRes(files: List<File>, baseDir: File) {
        val task = CompileTask(
            files.map { CompileFile(CompileFile.Type.Resource, it, baseDir, mockModule) },
            stagingDir
        )
        val result = resCompiler.compile(task)
        assertEquals(result.details.size, files.size)
        assertTrue(result.isAllSuccess)

        val flatOutput = result.outputs.filter { it.type == CompileOutput.Type.Flat }
        assertEquals(flatOutput.size, files.size, "expected: ${files}, actual: ${result.outputs}")
        flatOutput.forEach {
            assertEquals(it.type, CompileOutput.Type.Flat)
            assertTrue(it.file.exists())
            assertTrue(it.file.length() > 0)
        }
    }

    @Test
    fun compileArsc() {
        val task = CompileTask(
            flatFiles,
            stagingDir
        )
        val result = arscCompiler.compile(task)
        checkArscResult(task, result, 416, isRJavaChanged = false)
    }

    @Test
    fun compileArscStopsWhenLoadTableFails() {
        val invalidApk = File(buildDir, "invalid.apk").apply {
            writeText("invalid apk")
        }
        val invalidContext = context.copy(
            apkInfos = listOf(ApkInfo(invalidApk, androidApkPackage))
        )
        val compiler = ArscCompiler(invalidContext, mockParentDisposable)

        try {
            val result = compiler.compile(CompileTask(flatFiles, stagingDir))

            assertEquals("loadTable failed", result.details.first().getFailure().errorMessages)
        } finally {
            Disposer.dispose(compiler)
        }
    }

    private val baseDir = File(assetsAndroidDir, "app/src/main/res/")
    val resourceOverlayTask = CompileTask(
        listOf(
            CompileFile(CompileFile.Type.Resource, File(assetsAndroidDir, "app/src/main/res/layout/activity_main2.xml"), baseDir, mockModule),
            CompileFile(CompileFile.Type.Resource, File(assetsAndroidDir, "app/src/main/res/layout/activity_main3.xml"), baseDir, mockModule),
            CompileFile(CompileFile.Type.Resource, File(assetsAndroidDir, "app/src/main/res/drawable/ic_launcher_background.xml"), baseDir, mockModule),
            CompileFile(CompileFile.Type.Resource, File(assetsAndroidDir, "app/src/main/res/drawable/ic_launcher_background2.xml"), baseDir, mockModule),
        ),
        stagingDir
    )
    @Test
    open fun compileResourceOverlay() {
        val task = resourceOverlayTask

        val result = resourceOverlayCompiler.compile(task)
        checkArscResult(task, result, 4, isRJavaChanged = false)
    }

    /**
     * 1. Since LOLLIPOP MR1, the framework can handle silently ignoring unknown public attributes.
     * So aapt2 will create a v22 config if the resource file attributes that api level < min sdk level.
     *
     * 2. Using the w600dp qualifier automatically includes the v13 qualifier
     * because the available width qualifiers are new in API level 13.
     */
    @Test
    fun compileResourceOverlayWithAttrRules() {
        val layoutFile = CompileFile(CompileFile.Type.Resource,
            File(assetsAndroidDir, "app/src/main/res/layout/test_layout.xml"),
            File(assetsAndroidDir, "app/src/main/res"), mockModule)
        val layoutV22File = CompileFile(CompileFile.Type.Resource,
            File(assetsAndroidDir, "app/src/main/res/layout-v22/test_layout.xml"),
            File(assetsAndroidDir, "app/src/main/res"), mockModule)
        val newLayoutFile = CompileFile(CompileFile.Type.Resource,
            File(assetsAndroidModifySourceDir, "app/src/main/res/layout/test_layout2.xml"),
            File(assetsAndroidModifySourceDir, "app/src/main/res"), mockModule)
        val layoutW600DpFile = CompileFile(CompileFile.Type.Resource,
            File(assetsAndroidDir, "app/src/main/res/layout-w600dp/test_layout.xml"),
            File(assetsAndroidDir, "app/src/main/res"), mockModule)

        var task = CompileTask(
            listOf(layoutFile),
            stagingDir
        )
        stagingDir.clearDir()
        var result = resourceOverlayCompiler.compile(task)
        checkArscResult(task, result, 1, isRJavaChanged = false)

        task = CompileTask(
            listOf(layoutV22File),
            stagingDir
        )
        stagingDir.clearDir()
        result = resourceOverlayCompiler.compile(task)
        checkArscResult(task, result, 1, isRJavaChanged = false)

        task = CompileTask(
            listOf(layoutFile, layoutV22File),
            stagingDir
        )
        stagingDir.clearDir()
        result = resourceOverlayCompiler.compile(task)
        checkArscResult(task, result, 2, isRJavaChanged = false)

        task = CompileTask(
            listOf(newLayoutFile),
            stagingDir
        )
        stagingDir.clearDir()
        result = resourceOverlayCompiler.compile(task)
        checkArscResult(task, result, 2, isRJavaChanged = true)

        task = CompileTask(
            listOf(layoutW600DpFile),
            stagingDir
        )
        stagingDir.clearDir()
        result = resourceOverlayCompiler.compile(task)
        checkArscResult(task, result, 1, isRJavaChanged = false)

        task = CompileTask(
            listOf(layoutFile, layoutW600DpFile),
            stagingDir
        )
        stagingDir.clearDir()
        result = resourceOverlayCompiler.compile(task)
        checkArscResult(task, result, 2, isRJavaChanged = false)
    }


    /**
     * 3. If the resource file contains high level attr before and deleted now, we should still create v22 config
     * to override the old v22 config. Because appt2-inclink can not delete entry.
     */
    @Test
    fun compileResourceOverlayWithAttrRules2() {
        val layoutNoHighLevelAttrFile = CompileFile(CompileFile.Type.Resource,
            File(assetsAndroidModifySourceDir, "app/src/main/res/layout/test_layout3.xml"),
            File(assetsAndroidModifySourceDir, "app/src/main/res"), mockModule)

        val task = CompileTask(
            listOf(layoutNoHighLevelAttrFile),
            stagingDir
        )
        stagingDir.clearDir()
        val result = resourceOverlayCompiler.compile(task)
        checkArscResult(task, result, 2, isRJavaChanged = false)
    }

    /**
     * 4. A bug for aapt-inclink: .../app/src/main/res/layout/test_layout2.xml: error: file not found.
     * Happens when compile a new layout xml at the second time.
     */
    @Test
    fun compileResourceOverlayWithAttrRules3() {
        val newLayoutFile = CompileFile(CompileFile.Type.Resource,
            File(assetsAndroidModifySourceDir, "app/src/main/res/layout/test_layout2.xml"),
            File(assetsAndroidModifySourceDir, "app/src/main/res"), mockModule)

        var task = CompileTask(
            listOf(newLayoutFile),
            stagingDir
        )
        stagingDir.clearDir()
        var result = resourceOverlayCompiler.compile(task)
        checkArscResult(task, result, 2, isRJavaChanged = true)

        task = CompileTask(
            listOf(newLayoutFile),
            stagingDir
        )
        stagingDir.clearDir()
        result = resourceOverlayCompiler.compile(task)
        checkArscResult(task, result, 2, isRJavaChanged = false)
    }

    val resourceOverlayAddIdsTask = CompileTask(
        listOf(
            CompileFile(CompileFile.Type.Resource,
                File(assetsAndroidModifySourceDir, "app/src/main/res/layout/activity_main.xml"),
                File(assetsAndroidModifySourceDir, "app/src/main/res"),
                mockModule),
        ),
        stagingDir
    )

    @Test
    fun compileAddIdsLayout() {

        val result = resourceOverlayCompiler.compile(resourceOverlayAddIdsTask)

        checkArscResult(resourceOverlayAddIdsTask, result, 1, isRJavaChanged = true)

        val rFiles = result.outputs.filter { it.type == CompileOutput.Type.Java }
        assertTrue(rFiles.first().file.readText().contains("button999"))
    }

    @Test
    fun compileAddValues() {
        val task = CompileTask(
            listOf("attrs.xml", "arrays.xml", "colors.xml", "ids.xml", "strings.xml", "styles.xml").map {
                CompileFile(CompileFile.Type.Resource,
                    File(assetsAndroidModifySourceDir, "app/src/main/res/values/$it"),
                    File(assetsAndroidModifySourceDir, "app/src/main/res"),
                    mockModule)
            },
            stagingDir
        )

        val result = resourceOverlayCompiler.compile(task)

        checkArscResult(task, result, 0, isRJavaChanged = true)

        val containsIds = task.files.flatMap { file ->
            file.file.readLines().mapNotNull {
                // matches name="$1"
                Regex("name=\"([^\"]+)\"").find(it)?.groupValues?.get(1)
            }
        }

        val rFiles = result.outputs.filter { it.type == CompileOutput.Type.Java }
        val rFileText = rFiles.first().file.readText()
        containsIds.forEach {
            assertTrue(rFileText.contains(it), "r file not contains $it")
        }

        // styleable index output error on aapt2-inclink-2.19.9
        val containsValues = task.files.flatMap { file ->
            var index = 0
            file.file.readLines().mapNotNull {
                if (it.contains("<declare-styleable ")) {
                    index = 0
                }
                // matches name="$1"
                val name = Regex("<attr name=\"([^\"]+)\"").find(it)?.groupValues?.get(1) ?: return@mapNotNull  null
                "$name=${index++}"
            }
        }
        containsValues.forEach {
            assertTrue(rFileText.contains(it), "r file not contains $it")
        }
    }

    @Test
    fun compileSameNamedValuesFromDifferentResourceRoots() {
        val mainResDir = File(buildDir, "resource_roots/main/res")
        val legacyResDir = File(buildDir, "resource_roots/legacy/res")
        val mainStrings = File(mainResDir, "values/strings.xml").apply {
            parentFile.mkdirs()
            writeText("""
                <resources>
                    <string name="jugg_main_resource_root_value">main</string>
                </resources>
            """.trimIndent())
        }
        val legacyStrings = File(legacyResDir, "values/strings.xml").apply {
            parentFile.mkdirs()
            writeText("""
                <resources>
                    <string name="jugg_legacy_resource_root_value">legacy</string>
                </resources>
            """.trimIndent())
        }
        val task = CompileTask(
            listOf(
                CompileFile(CompileFile.Type.Resource, mainStrings, mainResDir, mockModule),
                CompileFile(CompileFile.Type.Resource, legacyStrings, legacyResDir, mockModule),
            ),
            stagingDir,
        )

        val result = resourceOverlayCompiler.compile(task)

        checkArscResult(task, result, 0, isRJavaChanged = true)
        val rFileText = result.outputs.first {
            it.type == CompileOutput.Type.Java && it.file.name == "R.java"
        }.file.readText()
        assertTrue(rFileText.contains("jugg_main_resource_root_value"))
        assertTrue(rFileText.contains("jugg_legacy_resource_root_value"))
    }

    @Test
    open fun compileStyleableLayout() {

        val compileStyleableLayoutTask = CompileTask(
            listOf(
                CompileFile(CompileFile.Type.Resource,
                    File(assetsAndroidDir, "app/src/main/res/layout/test_styleable_layout.xml"),
                    File(assetsAndroidDir, "app/src/main/res"),
                    mockModule),
            ),
            stagingDir
        )
        var result = resourceOverlayCompiler.compile(compileStyleableLayoutTask)
        checkArscResult(compileStyleableLayoutTask, result, 1, isRJavaChanged = false)

        val compileStyleableTask = CompileTask(
            listOf(
                CompileFile(CompileFile.Type.Resource,
                    File(assetsAndroidDir, "app/src/main/res/values/attrs.xml"),
                    File(assetsAndroidDir, "app/src/main/res"),
                    mockModule),
            ),
            stagingDir
        )
        stagingDir.clearDir()
        result = resourceOverlayCompiler.compile(compileStyleableTask)
        checkArscResult(compileStyleableTask, result, 0, isRJavaChanged = false)

        // error on appt2-2.19.8
        // error: resource com.example.myapplication:styleable/styleable_value has same ID 0x7f0d0000 as com.example.myapplication:styleable/ActionBar.
        stagingDir.clearDir()
        result = resourceOverlayCompiler.compile(compileStyleableLayoutTask)
        checkArscResult(compileStyleableLayoutTask, result, 1, isRJavaChanged = false)

        stagingDir.clearDir()
        result = resourceOverlayCompiler.compile(compileStyleableTask)
        checkArscResult(compileStyleableTask, result, 0, isRJavaChanged = false)
    }

    @Test
    fun compileResourceDirOverlay() {
        val task = CompileTask(
            listOf(
                CompileFile(CompileFile.Type.Resource,
                    File(assetsAndroidDir, "app/src/main/res"),
                    File(assetsAndroidDir, "app/src/main/res"),
                    mockModule
                ),
            ),
            stagingDir
        )

        val result = resourceOverlayCompiler.compile(task)
        // Keep in sync with android_demo_project/app/src/main/res (includes activity_e2e_probe.xml).
        checkArscResult(task, result, 37, isRJavaChanged = false)
    }

    @Test
    fun compileResourceEmptyDirOverlay() {
        val emptyResDir = File(buildDir, "empty_res")
        emptyResDir.deleteRecursively()
        emptyResDir.mkdirs()

        val task = CompileTask(
            listOf(
                CompileFile(CompileFile.Type.Resource,
                    emptyResDir,
                    emptyResDir,
                    mockModule
                ),
            ),
            stagingDir
        )

        val result = resourceOverlayCompiler.compile(task)
        assertTrue(result.isAllSuccess)
        assertTrue(result.outputs.isEmpty())
    }

    @Test
    fun compileResourceDirOverlayWithOldRes() {
        val compiler = ResourceOverlayCompiler(getViewBindingOnlyContext(), mockParentDisposable)
        try {
            compileResourceDirOverlayWithOldRes(compiler)
        } finally {
            Disposer.dispose(compiler)
        }
    }

    private fun compileResourceDirOverlayWithOldRes(resourceOverlayCompiler: ResourceOverlayCompiler) {
        val newResDir = File(buildDir, "new_res")
        newResDir.deleteRecursively()
        newResDir.mkdirs()
        val oldResDir = File(assetsAndroidDir, "app/src/main/res")
        oldResDir.copyRecursively(newResDir)

        val task = CompileTask(
            listOf(
                CompileFile(CompileFile.Type.Resource,
                    newResDir,
                    newResDir,
                    mockModule
                ).withDependencyName("mock_new_res")
                    .withOldRes(oldResDir),
            ),
            stagingDir
        )
        // test same res
        var result = resourceOverlayCompiler.compile(task)
        assertTrue(result.isAllSuccess)
        assertEquals(0, result.outputs.size)

        // test update res
        val oldFileList = listOf(
            "layout/activity_main.xml",
            "layout/test_styleable_layout.xml",
        )
        oldFileList.forEach { oldFile ->
            File(newResDir, oldFile).also {
                it.writeText(it.readText() + "\n<!-- test -->")
            }
        }
        task.outputDir.clearDir()
        result = resourceOverlayCompiler.compile(task)
        assertTrue(result.isAllSuccess)
        assertEquals(
            listOf(
                "${projectInfo.packageName.replace('.', '/')}/databinding/ActivityMainBinding.java",
                "${projectInfo.packageName.replace('.', '/')}/databinding/TestStyleableLayoutBinding.java",
                "resources.arsc",
                "res/layout/activity_main.xml",
                "res/layout/test_styleable_layout.xml",
            ).sorted(),
            result.outputs
                .map { it.relativeFile.path.replace('\\', '/') }.sorted()
        )

        // test incremental res
        val newFileList = listOf(
            "layout/activity_main_new.xml",
            "layout/test_styleable_layout_new.xml",
        )
        oldFileList.forEachIndexed { index, oldFile ->
            File(oldResDir, oldFile).copyTo(File(newResDir, newFileList[index]))
        }

        task.outputDir.clearDir()
        result = resourceOverlayCompiler.compile(task)
        assertTrue(result.isAllSuccess)
        assertEquals(
            listOf(
                "${projectInfo.packageName.replace('.', '/')}/R.java",
                "${projectInfo.packageName.replace('.', '/')}/databinding/ActivityMainBinding.java",
                "${projectInfo.packageName.replace('.', '/')}/databinding/TestStyleableLayoutBinding.java",
                "${projectInfo.packageName.replace('.', '/')}/databinding/ActivityMainNewBinding.java",
                "${projectInfo.packageName.replace('.', '/')}/databinding/TestStyleableLayoutNewBinding.java",
                "resources.arsc",
                "res/layout/activity_main.xml",
                "res/layout/test_styleable_layout.xml",
                "res/layout/activity_main_new.xml",
                "res/layout/test_styleable_layout_new.xml",
            ).sorted(),
            result.outputs
                .map { it.relativeFile.path.replace('\\', '/') }.sorted()
        )
    }

    private fun checkArscResult(task: CompileTask, result: CompileResult, exceptOverlayOutputSize: Int, isRJavaChanged: Boolean) {
        assertEquals(task.files.size, result.details.size)
        assertTrue(result.isAllSuccess)

        val rFiles = result.outputs.filter { it.type == CompileOutput.Type.Java && it.file.name == "R.java" }
        if (isRJavaChanged) {
            assertEquals(1, rFiles.size)
        } else {
            assertEquals(0, rFiles.size)
        }

        val resFiles = result.outputs.filter { it.type == CompileOutput.Type.Res }
        assertEquals(exceptOverlayOutputSize, resFiles.size - 1) // arsc is not included

        val arscFile = resFiles.filter { it.relativeFile.path == ARSC_FILE_NAME }
        assertEquals(1, arscFile.size)

        result.outputs.forEach {
            assertTrue(it.file.exists())
            assertTrue(it.file.length() > 0)
        }
    }

    @Test
    fun compileOverrideExistingStyleItemsAndParent() {
        val styleResDir = File(buildDir, "style_override_res").apply {
            deleteRecursively()
            mkdirs()
        }
        val frameworkXml = writeStyleXml(
            styleResDir,
            "values/style_probe_framework.xml",
            """
                <resources>
                    <style name="StyleProbeFramework" parent="StyleProbeBase">
                        <item name="android:textColor">#FF123456</item>
                    </style>
                </resources>
            """.trimIndent(),
        )
        val localXml = writeStyleXml(
            styleResDir,
            "values/style_probe_local.xml",
            """
                <resources>
                    <style name="StyleProbeLocal" parent="StyleProbeBase">
                        <item name="styleProbeToken">303</item>
                    </style>
                </resources>
            """.trimIndent(),
        )
        val deleteXml = writeStyleXml(
            styleResDir,
            "values/style_probe_delete.xml",
            """
                <resources>
                    <style name="StyleProbeDelete" parent="StyleProbeBase">
                        <item name="android:textSize">22sp</item>
                    </style>
                </resources>
            """.trimIndent(),
        )
        val parentRemovedXml = writeStyleXml(
            styleResDir,
            "values/style_probe_parent.xml",
            """
                <resources>
                    <style name="StyleProbeParentRemoval">
                        <item name="android:textSize">22sp</item>
                    </style>
                </resources>
            """.trimIndent(),
        )
        val v31Xml = writeStyleXml(
            styleResDir,
            "values-v31/style_probe_configuration.xml",
            """
                <resources>
                    <style name="StyleProbeConfiguration" parent="StyleProbeBase">
                        <item name="android:textColor">#FF654321</item>
                    </style>
                </resources>
            """.trimIndent(),
        )

        val task = CompileTask(
            listOf(frameworkXml, localXml, deleteXml, parentRemovedXml, v31Xml).map {
                CompileFile(CompileFile.Type.Resource, it, styleResDir, mockModule)
            },
            stagingDir,
        )
        stagingDir.clearDir()
        val result = resourceOverlayCompiler.compile(task)
        checkArscResult(task, result, 0, isRJavaChanged = false)

        val arscFile = result.outputs.first { it.relativeFile.path == ARSC_FILE_NAME }.file
        val dump = dumpCompiledResources(arscFile)

        val frameworkBlock = extractStyleBlock(dump, "StyleProbeFramework")
        assertTrue(frameworkBlock.contains("() (style) size=1"), frameworkBlock)
        assertTrue(frameworkBlock.contains("0x01010098=#ff123456"), frameworkBlock)
        assertFalse(frameworkBlock.contains("#ffff0000"), frameworkBlock)

        val localBlock = extractStyleBlock(dump, "StyleProbeLocal")
        assertTrue(localBlock.contains("() (style) size=1"), localBlock)
        assertTrue(localBlock.contains("=303"), localBlock)
        assertFalse(localBlock.contains("=101"), localBlock)

        val deleteBlock = extractStyleBlock(dump, "StyleProbeDelete")
        assertTrue(deleteBlock.contains("() (style) size=1"), deleteBlock)
        assertTrue(deleteBlock.contains("0x01010095=22.000000sp"), deleteBlock)
        assertFalse(deleteBlock.contains("0x01010098="), deleteBlock)

        val parentBlock = extractStyleBlock(dump, "StyleProbeParentRemoval")
        assertTrue(parentBlock.contains("() (style) size=1"), parentBlock)
        assertFalse(parentBlock.contains("parent="), parentBlock)
        assertTrue(parentBlock.contains("0x01010095=22.000000sp"), parentBlock)

        val configBlock = extractStyleBlock(dump, "StyleProbeConfiguration")
        assertTrue(configBlock.contains("() (style) size=1"), configBlock)
        assertTrue(configBlock.contains("0x01010098=#ffff0000"), configBlock)
        assertTrue(configBlock.contains("(v31) (style) size=1"), configBlock)
        assertTrue(configBlock.contains("0x01010098=#ff654321"), configBlock)
        assertFalse(configBlock.contains("#ffaa0000"), configBlock)
    }

    private fun writeStyleXml(resRoot: File, relativePath: String, content: String): File {
        return File(resRoot, relativePath).apply {
            parentFile.mkdirs()
            writeText(content)
        }
    }

    private fun dumpCompiledResources(arscFile: File): String {
        val baselineApk = getContext().apkInfos.first().baseApk!!.apkFile
        val manifestBytes = ZipFile(baselineApk).use { zip ->
            zip.getInputStream(zip.getEntry("AndroidManifest.xml")).readBytes()
        }
        val tempApk = File(buildDir, "style_override_dump.apk").apply { delete() }
        ZipOutputStream(tempApk.outputStream()).use { zos ->
            zos.putNextEntry(ZipEntry("AndroidManifest.xml"))
            zos.write(manifestBytes)
            zos.closeEntry()
            zos.putNextEntry(ZipEntry(ARSC_FILE_NAME))
            zos.write(arscFile.readBytes())
            zos.closeEntry()
        }
        val errorFile = File(buildDir, "style_override_dump.err").apply { delete() }
        val process = ProcessBuilder(
            Aapt2DaemonInvoker.getEmbeddedAapt2().absolutePath,
            "dump",
            "resources",
            tempApk.absolutePath,
        )
            .redirectError(errorFile)
            .start()
        val output = process.inputStream.bufferedReader().use { it.readText() }
        val exitCode = process.waitFor()
        val error = if (errorFile.exists()) errorFile.readText() else ""
        assertEquals(0, exitCode, error)
        return output
    }

    private fun extractStyleBlock(dump: String, styleName: String): String {
        val lines = dump.lineSequence().toList()
        val startIndex = lines.indexOfFirst { it.trim().endsWith("style/$styleName") }
        assertTrue(startIndex >= 0, "style/$styleName not found in resources dump")
        val endIndex = ((startIndex + 1) until lines.size)
            .firstOrNull { lines[it].trim().startsWith("resource ") || lines[it].trim().startsWith("type ") }
            ?: lines.size
        return lines.subList(startIndex, endIndex).joinToString("\n")
    }
    @Test
    fun compileOverrideExistingStyleItemsAndParentAcrossRounds() {
        val styleResDir = File(buildDir, "style_override_res").apply {
            deleteRecursively()
            mkdirs()
        }
        val defaultXml = writeStyleXml(
            styleResDir,
            "values/styles.xml",
            """
                <resources>
                    <style name="AppTheme">
                        <item name="colorPrimary">#FF112233</item>
                        <item name="android:textColor">#FF123456</item>
                    </style>
                </resources>
            """.trimIndent(),
        )
        val v31Xml = writeStyleXml(
            styleResDir,
            "values-v31/styles.xml",
            """
                <resources>
                    <style name="AppTheme" parent="Theme.AppCompat.Light.DarkActionBar">
                        <item name="android:textColor">#FF654321</item>
                    </style>
                </resources>
            """.trimIndent(),
        )

        val firstTask = CompileTask(
            listOf(defaultXml, v31Xml).map {
                CompileFile(CompileFile.Type.Resource, it, styleResDir, mockModule)
            },
            stagingDir,
        )
        stagingDir.clearDir()
        val firstResult = resourceOverlayCompiler.compile(firstTask)
        checkArscResult(firstTask, firstResult, 0, isRJavaChanged = false)

        val firstArsc = firstResult.outputs.first { it.relativeFile.path == ARSC_FILE_NAME }.file
        val firstBlock = extractStyleBlock(dumpCompiledResources(firstArsc), "AppTheme")
        assertTrue(firstBlock.contains("() (style) size=2"), firstBlock)
        assertFalse(firstBlock.substringBefore("(v31)").contains("parent="), firstBlock)
        assertTrue(firstBlock.contains("colorPrimary(") && firstBlock.contains("=#ff112233"), firstBlock)
        assertTrue(firstBlock.contains("0x01010098=#ff123456"), firstBlock)
        assertFalse(firstBlock.contains("colorPrimaryDark("), firstBlock)
        assertFalse(firstBlock.contains("colorAccent("), firstBlock)
        assertTrue(firstBlock.contains("(v31) (style) size=1"), firstBlock)
        assertTrue(firstBlock.contains("0x01010098=#ff654321"), firstBlock)

        val updatedV31Xml = writeStyleXml(
            styleResDir,
            "values-v31/styles.xml",
            """
                <resources>
                    <style name="AppTheme" parent="Theme.AppCompat.Light.DarkActionBar">
                        <item name="android:textColor">#FFAA00AA</item>
                    </style>
                </resources>
            """.trimIndent(),
        )
        val secondTask = CompileTask(
            listOf(CompileFile(CompileFile.Type.Resource, updatedV31Xml, styleResDir, mockModule)),
            stagingDir,
        )
        stagingDir.clearDir()
        val secondResult = resourceOverlayCompiler.compile(secondTask)
        checkArscResult(secondTask, secondResult, 0, isRJavaChanged = false)

        val secondArsc = secondResult.outputs.first { it.relativeFile.path == ARSC_FILE_NAME }.file
        val secondBlock = extractStyleBlock(dumpCompiledResources(secondArsc), "AppTheme")
        assertTrue(secondBlock.contains("() (style) size=2"), secondBlock)
        assertTrue(secondBlock.contains("0x01010098=#ff123456"), secondBlock)
        assertTrue(secondBlock.contains("(v31) (style) size=1"), secondBlock)
        assertTrue(secondBlock.contains("0x01010098=#ffaa00aa"), secondBlock)
        assertFalse(secondBlock.contains("#ff654321"), secondBlock)
    }

}
