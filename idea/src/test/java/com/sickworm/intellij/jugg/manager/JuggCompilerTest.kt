package com.sickworm.intellij.jugg.manager

import com.sickworm.intellij.jugg.compiler.CompileFile
import com.sickworm.intellij.jugg.compiler.CompileOutput
import com.sickworm.intellij.jugg.compiler.withDependencyName
import com.sickworm.intellij.jugg.compiler.withRPackageName
import com.sickworm.intellij.jugg.deploy.classSigName
import com.sickworm.intellij.jugg.deploy.data.ApkParser
import com.sickworm.intellij.jugg.deploy.desugarDefaultInterfaceSuffix
import com.sickworm.intellij.jugg.mock.androidApkPackage
import com.sickworm.intellij.jugg.mock.assetsAndroidDir
import com.sickworm.intellij.jugg.mock.AssembleAndroidProjectOnce
import com.sickworm.intellij.jugg.mock.GradleBuildHelper
import com.sickworm.intellij.jugg.mock.logger
import com.sickworm.intellij.jugg.mock.projectInfo
import com.sickworm.intellij.jugg.project.runtime.JuggPathManager
import com.sickworm.intellij.jugg.project.info.ProjectInfoSerializer
import com.sickworm.intellij.jugg.project.change.ChangedFile
import com.sickworm.intellij.jugg.project.info.JuggProjectInfo
import com.sickworm.intellij.jugg.project.info.ModuleDependency
import com.sickworm.intellij.jugg.project.info.ModuleInfo
import com.sickworm.intellij.jugg.project.info.ComposeResourceSupportStatus
import org.junit.AfterClass
import org.junit.Before
import org.junit.BeforeClass
import org.junit.Test
import java.io.File
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class JuggCompilerTest {

    companion object {
        private val jugg = MockJugg()
    }

    @Before
    fun resetAllState() {
        jugg.dryFullCompile()
        assertTrue(jugg.deployStateManager.deployState.isReadyIncCompile)
    }

    /*******************************************************************
     * Source file test case:
     * language:    java / kotlin / java + kotlin
     * operation:   add / remove / update value / change signature
     * type:        static / non-static
     * object:      class / method / variable
     * count:       single / multiple
     *
     * other case:
     * * Part files compile failed
     * * Kotlin multiple class in one file
     * * Kotlin const value update (diffusion compilation)
     * * Kotlin inline method (diffusion compilation)
     *******************************************************************/

    @Test
    fun testButterKnifeAnnotationChangeCompilesGeneratedBinding() {
        val pkg = "com.sickworm.jugg.demo.testcase.butterknife"
        val source = File(assetsAndroidDir, "app/src/main/java/${pkg.replace('.', '/')}/KotlinBindings.kt")
        changeAndRevert(source, "@field:BV(R.id.butterknife_kotlin_title)", "@field:BV(R.id.butterknife_java_title)") {
            jugg.notifyFileChanges(listOf(source))
            jugg.compileChangedFiles()
            assertTrue(jugg.deployFileManager.getUncompiledFiles().isEmpty())
            val generated = File(jugg.pathManager.stagingDir, "classes/${pkg.replace('.', '/')}/KotlinBindings_ViewBinding.dex")
            assertTrue(generated.isFile && generated.length() > 0, "Missing regenerated ButterKnife DEX")
            val sources = jugg.pathManager.juggRootDir.walkTopDown()
                .filter { it.name == "KotlinBindings_ViewBinding.java" }.toList()
            assertTrue(sources.any { it.readText().contains("R.id.butterknife_java_title") })
        }
    }

    // java class

    @Test
    fun testJavaClassAddSingle() {
        jugg.changeFileAndNotify("TestNewJavaFile.java" to "TestNewJavaFile.java")
        jugg.checkCompileResult("TestNewJavaFile.java", newClassesSize = 1)
    }

    @Test
    fun testJavaClassAddMultiple() {
        jugg.changeFileAndNotify(
            "TestNewJavaFile.java" to "TestNewJavaFile.java",
            "TestNewJavaFile2.java" to "TestNewJavaFile2.java")
        jugg.checkCompileResult("TestNewJavaFile.java", "TestNewJavaFile2.java", newClassesSize = 2)
    }

    @Test
    fun testJavaClassChangeSignature() {
        jugg.changeFileAndNotify("MainActivity2.changeSignature.java" to "MainActivity2.java")
        jugg.checkCompileResult("MainActivity2.java", hotFixModifiedClassesSize = 1)

        jugg.dryDeploy()

        // second time deploy will be hot reload
        jugg.changeFileAndNotify("MainActivity2.changeSignature.java" to "MainActivity2.java")
        jugg.checkCompileResult("MainActivity2.java", hotReloadModifiedClassesSize = 1)
    }

    // kotlin class

    @Test
    fun testKotlinMethodBodyChangePreservesGradleModuleName() {
        val classPath = "com/sickworm/jugg/demo/testcase/kotlinmodule/ModuleNameCase"
        val source = File(assetsAndroidDir, "app/src/main/java/$classPath.kt")
        changeAndRevert(source, "\"baseline\"", "\"incremental\"") {
            jugg.notifyFileChanges(listOf(source))
            jugg.compileChangedFiles()
            val dex = File(jugg.pathManager.stagingDir, "classes/$classPath.dex")
            assertTrue(dex.isFile, "Missing incremental DEX for ModuleNameCase")
            val methods = ApkParser().parseDexFiles(listOf(dex)).classDeployItems.single()
                .classNodes.single().methods.map { it.name }
            assertEquals(listOf("label\$jugg_demo_debug"), methods.filter { it.startsWith("label") })
        }
    }

    @Test
    fun testKotlinClassAddSingle() {
        jugg.changeFileAndNotify("TestNewKotlinFile.kt" to "TestNewKotlinFile.kt")
        jugg.checkCompileResult("TestNewKotlinFile.kt", newClassesSize = 1)
    }

    @Test
    fun testKotlinClassAddMultiple() {
        jugg.changeFileAndNotify(
            "TestNewKotlinFile.kt" to "TestNewKotlinFile.kt",
            "TestNewKotlinFile2.kt" to "TestNewKotlinFile2.kt")
        jugg.checkCompileResult("TestNewKotlinFile.kt", "TestNewKotlinFile2.kt", newClassesSize = 2)
    }

    @Test
    fun testKotlinClassChangeSignature() {
        // there is an inner class inside MainActivity.kt
        // ↑ we disable desugar for now so no more inner class

        jugg.changeFileAndNotify("MainActivity.changeSignature.kt" to "MainActivity.kt")
        jugg.checkCompileResult("MainActivity.kt",
            newClassesSize = 0,
            hotReloadModifiedClassesSize = 1,
            hotFixModifiedClassesSize = 1)

        jugg.dryDeploy()

        // second time deploy will be hot reload
        jugg.changeFileAndNotify("MainActivity.changeSignature.kt" to "MainActivity.kt")
        jugg.checkCompileResult("MainActivity.kt", hotReloadModifiedClassesSize = 2)
    }

    // java method

    @Test
    fun testJavaMethodAddSingle() {
        jugg.changeFileAndNotify("MainActivity2.addMethod.java" to "MainActivity2.java")
        jugg.checkCompileResult("MainActivity2.java", hotReloadModifiedClassesSize = 1)
    }

    @Test
    fun testJavaMethodRemoveSingle() {
        jugg.changeFileAndNotify("MainActivity2.removeMethod.java" to "MainActivity2.java")
        jugg.checkCompileResult("MainActivity2.java", hotFixModifiedClassesSize = 1)

        jugg.dryDeploy()

        // second time deploy will be hot reload
        jugg.changeFileAndNotify("MainActivity2.removeMethod.java" to "MainActivity2.java")
        jugg.checkCompileResult("MainActivity2.java", hotReloadModifiedClassesSize = 1)
    }

    @Test
    fun testJavaMethodChangeReturn() {
        jugg.changeFileAndNotify("MainActivity2.changeMethodReturn.java" to "MainActivity2.java")
        jugg.checkCompileResult("MainActivity2.java", hotFixModifiedClassesSize = 1)

        jugg.dryDeploy()

        // second time deploy will be hot reload
        jugg.changeFileAndNotify("MainActivity2.changeMethodReturn.java" to "MainActivity2.java")
        jugg.checkCompileResult("MainActivity2.java", hotReloadModifiedClassesSize = 1)
    }

    @Test
    fun testJavaMethodChangeArgument() {
        jugg.changeFileAndNotify("MainActivity2.changeMethodArgument.java" to "MainActivity2.java")
        jugg.checkCompileResult("MainActivity2.java", hotFixModifiedClassesSize = 1)

        jugg.dryDeploy()

        // second time deploy will be hot reload
        jugg.changeFileAndNotify("MainActivity2.changeMethodArgument.java" to "MainActivity2.java")
        jugg.checkCompileResult("MainActivity2.java", hotReloadModifiedClassesSize = 1)
    }

    @Test
    fun testJavaMethodChangeReturnThenChangeArgument() {
        jugg.changeFileAndNotify("MainActivity2.changeMethodReturn.java" to "MainActivity2.java")
        jugg.checkCompileResult("MainActivity2.java", hotFixModifiedClassesSize = 1)

        jugg.dryDeploy()

        // second time deploy will be hot reload
        jugg.changeFileAndNotify("MainActivity2.changeMethodArgument.java" to "MainActivity2.java")
        jugg.checkCompileResult("MainActivity2.java", hotFixModifiedClassesSize = 1)
    }

    @Test
    fun testJavaMethodChangeContent() {
        jugg.changeFileAndNotify("MainActivity2.changeContent.java" to "MainActivity2.java")
        jugg.checkCompileResult("MainActivity2.java", hotReloadModifiedClassesSize = 1)
    }

    @Test
    fun testInheritedDefaultInterfaceOverrideIsKept() {
        val packageName = "com.sickworm.jugg.demo.testcase.defaultinterface"
        jugg.changeFileAndNotify(
            "ParentOverrideChildClass.addMarker.java" to "ParentOverrideChildClass.java",
            directory = "app/src/main/java/${packageName.replace('.', '/')}",
        )

        val dexFile = File(
            jugg.pathManager.stagingDir,
            "classes/${packageName.replace('.', '/')}/ParentOverrideChildClass.dex",
        )
        assertTrue(dexFile.isFile)
        val parsedDex = ApkParser().parseDexFiles(listOf(dexFile))
        assertFalse(parsedDex.methodRefs.any { it.key.owner.endsWith(desugarDefaultInterfaceSuffix) })
    }

    @Test
    fun testAddedDefaultInterfaceMethodSynthesizesBridgeOnImpl() {
        val packagePath = "com/sickworm/jugg/demo/testcase/defaultinterface"
        val interfaceFile = File(assetsAndroidDir, "library1/src/main/java/$packagePath/AddedDefaultMethodInterface.java")
        val hostFile = File(assetsAndroidDir, "app/src/main/java/$packagePath/AddedDefaultMethodHost.java")
        val patchedInterface = """
            package com.sickworm.jugg.demo.testcase.defaultinterface;

            public interface AddedDefaultMethodInterface {
                void onChanged();

                default void onEntryReturned(String value) {
                }
            }
        """.trimIndent() + "\n"
        val patchedHost = """
            package com.sickworm.jugg.demo.testcase.defaultinterface;

            public class AddedDefaultMethodHost {
                private final AddedDefaultMethodInterface listener = new AddedDefaultMethodInterface() {
                    @Override
                    public void onChanged() {
                        // incremental
                    }
                };

                public AddedDefaultMethodInterface getListener() {
                    return listener;
                }
            }
        """.trimIndent() + "\n"

        val originalInterface = interfaceFile.readBytes()
        val originalHost = hostFile.readBytes()
        try {
            interfaceFile.writeText(patchedInterface)
            hostFile.writeText(patchedHost)

            jugg.notifyFileChanges(listOf(interfaceFile, hostFile))
            jugg.compileChangedFiles()
            assertTrue(jugg.deployFileManager.getUncompiledFiles().isEmpty())

            val interfaceDex = File(jugg.pathManager.stagingDir, "classes/$packagePath/AddedDefaultMethodInterface.dex")
            val companionDex = File(
                jugg.pathManager.stagingDir,
                "classes/$packagePath/AddedDefaultMethodInterface\$-CC.dex",
            )
            val implDex = File(jugg.pathManager.stagingDir, "classes/$packagePath/AddedDefaultMethodHost\$1.dex")
            assertTrue(interfaceDex.isFile, "Missing desugared interface DEX")
            assertTrue(companionDex.isFile, "Missing desugared interface companion DEX (\$-CC)")
            assertTrue(implDex.isFile, "Missing implementing anonymous class DEX")

            val interfaceNode = ApkParser().parseDexFiles(listOf(interfaceDex))
                .classDeployItems.single().classNodes.single()
            val desugaredInterfaceMethod = interfaceNode.methods.find { it.name == "onEntryReturned" }
            assertTrue(
                desugaredInterfaceMethod != null && desugaredInterfaceMethod.isAbstract,
                "Expected desugared interface method onEntryReturned to be abstract, actual=${interfaceNode.methods}",
            )

            val implNode = ApkParser().parseDexFiles(listOf(implDex))
                .classDeployItems.single().classNodes.single()
            val bridgeMethod = implNode.methods.find { it.name == "onEntryReturned" }
            assertTrue(
                bridgeMethod != null && !bridgeMethod.isAbstract,
                "Expected D8 to synthesize concrete bridge method onEntryReturned on AddedDefaultMethodHost\$1, actual methods=${implNode.methods}",
            )
        } finally {
            interfaceFile.writeBytes(originalInterface)
            hostFile.writeBytes(originalHost)
        }
    }

    @Test
    fun testAddedDefaultInterfaceMethodOnlySynthesizesBridgeOnEffectedImpl() {
        val packagePath = "com/sickworm/jugg/demo/testcase/defaultinterface"
        val interfaceFile = File(assetsAndroidDir, "library1/src/main/java/$packagePath/AddedDefaultMethodInterface.java")
        val patchedInterface = """
            package com.sickworm.jugg.demo.testcase.defaultinterface;

            public interface AddedDefaultMethodInterface {
                void onChanged();

                default void onEntryReturned(String value) {
                }
            }
        """.trimIndent() + "\n"

        val originalInterface = interfaceFile.readBytes()
        try {
            interfaceFile.writeText(patchedInterface)

            jugg.notifyFileChanges(listOf(interfaceFile))
            jugg.compileChangedFiles()
            assertTrue(jugg.deployFileManager.getUncompiledFiles().isEmpty())

            val implDex = File(jugg.pathManager.stagingDir, "classes/$packagePath/AddedDefaultMethodHost\$1.dex")
            assertTrue(implDex.isFile, "Expected effected implementing class DEX to be recompiled")

            val implNode = ApkParser().parseDexFiles(listOf(implDex))
                .classDeployItems.single().classNodes.single()
            val bridgeMethod = implNode.methods.find { it.name == "onEntryReturned" }
            assertTrue(
                bridgeMethod != null && !bridgeMethod.isAbstract,
                "Expected D8 to synthesize concrete bridge method onEntryReturned on effected AddedDefaultMethodHost\$1, actual methods=${implNode.methods}",
            )
        } finally {
            interfaceFile.writeBytes(originalInterface)
        }
    }

    // java static method, skip because I don't have static method on demo project, and
    // I need to implement auto-build on demo project apk first

    // kotlin method, skip because I don't want to write now

    // java variable

    @Test
    fun testJavaVariableAdd() {
        jugg.changeFileAndNotify("MainActivity2.java" to "MainActivity2.java")
        jugg.checkCompileResult("MainActivity2.java", hotReloadModifiedClassesSize = 1)
    }

    @Test
    fun testCompileResDir() {
        val file = ChangedFile(
            CompileFile.Type.Resource,
            File(assetsAndroidDir, "app/src/main/res"),
            File(assetsAndroidDir, "app/src/main/res"),
            jugg.compileContextManager.compileContext.applicationModule!!,
        )
        jugg.deployFileManager.addChangedFile(listOf(file))
        jugg.juggManager.compileChanges()

        assertEquals(0, jugg.deployFileManager.getUncompiledFiles().size)
        var deployData = jugg.deployFileManager.getDeployData()
        assertTrue(deployData.isFullRes)
        jugg.dryDeploy()

        file.file.setLastModified(file.file.lastModified() + 1_000)
        jugg.deployFileManager.addChangedFile(listOf(file))
        jugg.juggManager.compileChanges()
        assertEquals(0, jugg.deployFileManager.getUncompiledFiles().size)
        deployData = jugg.deployFileManager.getDeployData()
        println("deployData.overlays.size ${deployData.overlays.size}")
        assertFalse(deployData.isFullRes)
        assertTrue(deployData.overlays.size > 10) // 10 is just an approximate number
    }

    @Test
    fun `external AAR resource update generates library namespace R dex`() {
        val fixtureRoot = Files.createTempDirectory("jugg-external-aar-resource").toFile()
        try {
            val tempModule = jugg.compileContextManager.compileContext.tempModule
            val manifest = File(fixtureRoot, "AndroidManifest.xml").apply {
                writeText("<manifest package=\"com.example.external\" />")
            }
            val resDir = File(fixtureRoot, "res")
            val strings = File(resDir, "values/strings.xml").apply {
                parentFile.mkdirs()
                writeText("<resources><string name=\"external_new_title\">new</string></resources>")
            }
            val dependencyName = "com.example:external-resource:1.0.1"
            jugg.deployFileManager.addChangedFile(
                listOf(
                    ChangedFile(CompileFile.Type.AndroidManifest, manifest, manifest, tempModule)
                        .withDependencyName(dependencyName),
                    ChangedFile(CompileFile.Type.Resource, strings, resDir, tempModule)
                        .withDependencyName(dependencyName)
                        .withRPackageName("com.example.external"),
                )
            )

            jugg.compileChangedFiles()

            assertTrue(jugg.deployFileManager.getUncompiledFiles().isEmpty())
            val stagingDexFiles = jugg.deployFileManager.getStagingFiles().filter {
                it.type == CompileOutput.Type.Dex &&
                        it.file.invariantSeparatorsPath.contains("/com/example/external/")
            }
            assertTrue(
                stagingDexFiles.any { it.file.name == "R.dex" },
                "external AAR R dex was not generated, staging dex: ${stagingDexFiles.map { it.file.name }}",
            )

            // The external AAR bytecode reads its own namespace R class, so the renamed R$string
            // must carry the resource field added in this round.
            val rStringDexFiles = stagingDexFiles.filter { it.file.name == "R\$string.dex" }
            assertTrue(
                rStringDexFiles.size == 1,
                "expect one external AAR R\$string dex, staging dex: ${stagingDexFiles.map { it.file.name }}",
            )
            val rStringClassNodes = ApkParser().parseDexFiles(listOf(rStringDexFiles.single().file))
                .classDeployItems.flatMap { it.classNodes }
            val rStringClassName = "com.example.external.R\$string".classSigName
            val rStringClasses = rStringClassNodes.filter { it.className == rStringClassName }
            assertTrue(
                rStringClasses.size == 1,
                "external AAR R\$string dex has no renamed class, classes: ${rStringClassNodes.map { it.className }}",
            )
            assertTrue(
                rStringClasses.single().fields.any { it.name == "external_new_title" },
                "external AAR R\$string dex has no new field, fields: ${rStringClasses.single().fields.map { it.name }}",
            )
        } finally {
            fixtureRoot.deleteRecursively()
        }
    }

    @Test
    fun testAssetDir() {
        val file = ChangedFile(
            CompileFile.Type.Asset,
            File(assetsAndroidDir, "app/src/main/assets"),
            File(assetsAndroidDir, "app/src/main/assets"),
            jugg.compileContextManager.compileContext.applicationModule!!,
        )
        jugg.deployFileManager.addChangedFile(listOf(file))
        jugg.juggManager.compileChanges()

        assertEquals(0, jugg.deployFileManager.getUncompiledFiles().size)
        var deployData = jugg.deployFileManager.getDeployData()
        assertTrue(deployData.isFullRes)
        jugg.dryDeploy()

        file.file.setLastModified(file.file.lastModified() + 1_000)
        jugg.deployFileManager.addChangedFile(listOf(file))
        jugg.juggManager.compileChanges()
        assertEquals(0, jugg.deployFileManager.getUncompiledFiles().size)
        deployData = jugg.deployFileManager.getDeployData()
        println("deployData.overlays.size ${deployData.overlays.size}")
        assertFalse(deployData.isFullRes)
        assertTrue(deployData.overlays.size > 1)
    }

    @Test
    fun testKotlinPageShouldRewriteKuiklyGeneratedEntry() {
        val route = "jugg_integration_page"
        val pageAnnotationFile = File(
            assetsAndroidDir,
            "app/src/main/java/com/tencent/kuikly/core/annotations/Page.kt",
        )
        val pageSourceFile = File(assetsAndroidDir, "app/src/main/java/com/example/myapplication/JuggAptPage.kt")
        val generatedEntryFile = File(
            jugg.compileContextManager.compileContext.applicationModule!!.buildPathInfo.generatedKspSourcePath,
            "KuiklyCoreEntry.kt",
        )

        val pageAnnotationSource = """
            package com.tencent.kuikly.core.annotations

            annotation class Page(val route: String)
        """.trimIndent()
        val pageSource = """
            package com.example.myapplication

            import com.tencent.kuikly.core.annotations.Page

            @Page("$route")
            class JuggAptPage
        """.trimIndent()
        val entrySource = """
            package com.example.myapplication.generated

            object BridgeManager {
                fun registerPageRouter(route: String, creator: () -> Any?) {
                }
            }

            object KuiklyCoreEntry {
                fun triggerRegisterPages() {
                }
            }
        """.trimIndent()

        withPatchedFiles(
            pageAnnotationFile to pageAnnotationSource,
            pageSourceFile to pageSource,
            generatedEntryFile to entrySource,
        ) {
            jugg.notifyFileChanges(listOf(pageAnnotationFile, pageSourceFile))
            jugg.compileChangedFiles()

            assertEquals(0, jugg.deployFileManager.getUncompiledFiles().size)
            val dexFile = File(jugg.pathManager.stagingDir, "classes/${androidApkPackage.replace('.', '/')}/JuggAptPage.dex")
            assertTrue(dexFile.exists(), "Expected dex exists: ${dexFile.absolutePath}")

            val entryContent = generatedEntryFile.readText()
            assertTrue(entryContent.contains("""BridgeManager.registerPageRouter("$route")"""))
            assertTrue(entryContent.contains("com.example.myapplication.JuggAptPage()"))
        }
    }

    @Test
    fun testKotlinPageShouldCompileGeneratedEntryAfterUnrelatedFailureFixed() {
        val route = "jugg_retry_page"
        val sourceDir = File(assetsAndroidDir, "app/src/main/java/com/example/myapplication")
        val pageAnnotationFile = File(
            assetsAndroidDir,
            "app/src/main/java/com/tencent/kuikly/core/annotations/Page.kt",
        )
        val pageSourceFile = File(sourceDir, "JuggAptRetryPage.kt")
        val unrelatedSourceFile = File(sourceDir, "JuggAptUnrelated.kt")
        val generatedEntryFile = File(
            jugg.compileContextManager.compileContext.applicationModule!!.buildPathInfo.generatedKspSourcePath,
            "KuiklyCoreEntry.kt",
        )
        val pageAnnotationSource = """
            package com.tencent.kuikly.core.annotations

            annotation class Page(val route: String)
        """.trimIndent()
        val pageSource = """
            package com.example.myapplication

            import com.tencent.kuikly.core.annotations.Page

            @Page("$route")
            class JuggAptRetryPage
        """.trimIndent()
        val brokenUnrelatedSource = """
            package com.example.myapplication

            class JuggAptUnrelated {
                fun value(): String = missingValue
            }
        """.trimIndent()
        val validUnrelatedSource = """
            package com.example.myapplication

            class JuggAptUnrelated {
                fun value(): String = "fixed"
            }
        """.trimIndent()
        val entrySource = """
            package com.example.myapplication.generated

            object BridgeManager {
                fun registerPageRouter(route: String, creator: () -> Any?) {
                }
            }

            object KuiklyCoreEntry {
                fun triggerRegisterPages() {
                }
            }
        """.trimIndent()

        withPatchedFiles(
            pageAnnotationFile to pageAnnotationSource,
            pageSourceFile to pageSource,
            unrelatedSourceFile to brokenUnrelatedSource,
            generatedEntryFile to entrySource,
        ) {
            jugg.notifyFileChanges(listOf(pageAnnotationFile, pageSourceFile, unrelatedSourceFile))
            jugg.compileChangedFiles()
            assertTrue(jugg.deployFileManager.getUncompiledFiles().isNotEmpty())

            unrelatedSourceFile.writeText(validUnrelatedSource)
            jugg.notifyFileChanges(listOf(unrelatedSourceFile))
            jugg.compileChangedFiles()

            assertEquals(0, jugg.deployFileManager.getUncompiledFiles().size)
            val pageDexFile = File(
                jugg.pathManager.stagingDir,
                "classes/${androidApkPackage.replace('.', '/')}/JuggAptRetryPage.dex",
            )
            assertTrue(pageDexFile.exists(), "Expected page dex exists: ${pageDexFile.absolutePath}")
            val entryDexFile = File(
                jugg.pathManager.stagingDir,
                "classes/com/example/myapplication/generated/KuiklyCoreEntry.dex",
            )
            assertTrue(entryDexFile.exists(), "Expected generated entry dex exists: ${entryDexFile.absolutePath}")
        }
    }

    private fun withPatchedFiles(vararg patches: Pair<File, String>, block: () -> Unit) {
        val backup = patches.associate { (file, _) -> file to if (file.exists()) file.readText() else null }
        val createdDirs = mutableListOf<File>()
        try {
            patches.forEach { (file, newContent) ->
                var parent = file.parentFile
                val missingAncestors = mutableListOf<File>()
                while (parent != null && !parent.exists()) {
                    missingAncestors += parent
                    parent = parent.parentFile
                }
                if (missingAncestors.isNotEmpty()) {
                    file.parentFile?.mkdirs()
                    createdDirs += missingAncestors
                }
                file.writeText(newContent)
            }
            block()
        } finally {
            backup.forEach { (file, oldContent) ->
                when (oldContent) {
                    null -> if (file.exists()) file.delete()
                    else -> file.writeText(oldContent)
                }
            }
            createdDirs.forEach { dir ->
                if (dir.isDirectory && dir.listFiles().isNullOrEmpty()) {
                    dir.delete()
                }
            }
        }
    }
}

/**
 * Reproduces KMP Compose resource generation and commonMain compiler argument failures.
 */
class KmpComposeFlowReproTest {

    companion object {
        private const val FIXTURE_COMPILE_COMMAND =
            "./gradlew :app:assembleDebug"
        private val pathManager = JuggPathManager(projectInfo.projectRoot)
        private val projectInfoFiles = listOf(pathManager.ideProjectInfoFile, pathManager.gradleProjectInfoFile)
        private val projectInfoBackups = mutableMapOf<File, ByteArray?>()

        @BeforeClass
        @JvmStatic
        fun prepareFixture() {
            AssembleAndroidProjectOnce.ensure()
            projectInfoFiles.forEach { file ->
                projectInfoBackups[file] = file.takeIf { it.exists() }?.readBytes()
            }

            try {
                GradleBuildHelper.switchKotlinVersion("2.1")
                assembleFixture()
                writeCommonMainIdeProjectInfo("2.1")
            } catch (throwable: Throwable) {
                restoreFixture()
                throw throwable
            }
        }

        @AfterClass
        @JvmStatic
        fun restoreFixture() {
            try {
                GradleBuildHelper.switchKotlinVersion("1.9")
                AssembleAndroidProjectOnce.forceRecompile(isNeedClean = false)
            } finally {
                projectInfoBackups.forEach { (file, content) ->
                    if (content == null) {
                        file.delete()
                    } else {
                        file.parentFile?.mkdirs()
                        file.writeBytes(content)
                    }
                }
            }
        }

        private fun assembleFixture(extraArgs: List<String> = emptyList()) {
            val initScript = File("../main/src/main/resources/gradle/readProjectInfo.gradle.kts").absoluteFile
            val command = listOf(
                "./gradlew",
                ":app:assembleDebug",
                "--no-daemon",
                "-I",
                initScript.absolutePath,
            ) + extraArgs
            val process = ProcessBuilder(command)
                .directory(projectInfo.projectRoot)
                .redirectErrorStream(true)
                .start()
            val output = process.inputStream.bufferedReader().readText()
            val exitCode = process.waitFor()
            check(exitCode == 0) {
                "KMP Compose fixture assemble failed:\n$output"
            }
        }

        private fun writeCommonMainIdeProjectInfo(version: String) {
            val gradleProjectInfo = ProjectInfoSerializer(pathManager.gradleProjectInfoFile, logger).load()
                ?: error("KMP Compose Gradle project info was not generated")
            val parentModule = gradleProjectInfo.modules["kmpCompose"]
                ?: error("kmpCompose module was not found in Gradle project info")
            val composeInfo = parentModule.composeResourceInfo ?: error("Compose resource info missing")
            assertEquals(ComposeResourceSupportStatus.Supported, composeInfo.supportStatus)
            assertEquals("com.sickworm.jugg.demo.kmp.generated.resources", composeInfo.packageName)
            assertTrue(composeInfo.generatorClasspath.any { it.name.startsWith("compose-gradle-plugin-") })
            if (version == "1.9") {
                assertTrue(composeInfo.usesLegacyGenerator)
                assertEquals(setOf("commonMain"), composeInfo.resourceDirectories.map { it.sourceSetName }.toSet())
                assertEquals("", composeInfo.assetRelativePath)
            } else {
                assertTrue(composeInfo.publicResClass)
                assertTrue(composeInfo.resourceDirectories.map { it.sourceSetName }.containsAll(setOf("commonMain", "androidMain")))
                assertTrue(composeInfo.resourceDirectories.any { it.directory.path.endsWith("src/androidMain/customComposeResources") })
                assertEquals(
                    "composeResources/com.sickworm.jugg.demo.kmp.generated.resources",
                    composeInfo.assetRelativePath.replace('\\', '/'),
                )
            }
            writeIdeSourceSetProjectInfo(parentModule)
        }

        private fun writeIdeSourceSetProjectInfo(parentModule: ModuleInfo) {
            val ownerModule = parentModule.copy(
                moduleType = ModuleInfo.Type.Unknown,
                libraryDependencies = emptyList(),
                runtimeLibraryDependencies = emptyList(),
            )
            val commonMainModule = ModuleInfo.virtualModule.copy(
                name = "kmpCompose.commonMain",
                moduleType = ModuleInfo.Type.Unknown,
                moduleRootDir = parentModule.moduleRootDir,
                projectRootDir = parentModule.projectRootDir,
                sourceDirs = listOf(
                    File(parentModule.moduleRootDir, "src/commonMain/kotlin"),
                    File(parentModule.moduleRootDir, "src/sharedMain/kotlin"),
                ),
                buildVariant = parentModule.buildVariant,
                buildPathInfo = parentModule.buildPathInfo,
            )
            ProjectInfoSerializer(pathManager.ideProjectInfoFile, logger).save(
                JuggProjectInfo(
                    modules = mapOf(
                        ownerModule.name to ownerModule,
                        commonMainModule.name to commonMainModule,
                    ),
                    agpR8Classpath = null,
                )
            )
        }

        private fun writeCrossModuleIdeProjectInfo() {
            val gradleProjectInfo = ProjectInfoSerializer(pathManager.gradleProjectInfoFile, logger).load()
                ?: error("KMP Compose Gradle project info was not generated")
            val appModule = gradleProjectInfo.modules["app"]
                ?: error("app module was not found in Gradle project info")
            val kmpModule = gradleProjectInfo.modules["kmpCompose"]
                ?: error("kmpCompose module was not found in Gradle project info")
            val appOwner = appModule.copy(
                moduleType = ModuleInfo.Type.Unknown,
                moduleDependencies = listOf(ModuleDependency("library1")),
                libraryDependencies = emptyList(),
                runtimeLibraryDependencies = emptyList(),
            )
            val appCommonMain = ModuleInfo.virtualModule.copy(
                name = "app.commonMain",
                moduleType = ModuleInfo.Type.Unknown,
                moduleRootDir = appModule.moduleRootDir,
                projectRootDir = appModule.projectRootDir,
                sourceDirs = listOf(File(appModule.moduleRootDir, "src/main/java")),
                buildVariant = appModule.buildVariant,
                buildPathInfo = appModule.buildPathInfo,
            )
            val kmpOwner = kmpModule.copy(
                moduleType = ModuleInfo.Type.Unknown,
                libraryDependencies = emptyList(),
                runtimeLibraryDependencies = emptyList(),
            )
            val kmpCommonMain = ModuleInfo.virtualModule.copy(
                name = "kmpCompose.commonMain",
                moduleType = ModuleInfo.Type.Unknown,
                moduleRootDir = kmpModule.moduleRootDir,
                projectRootDir = kmpModule.projectRootDir,
                sourceDirs = listOf(
                    File(kmpModule.moduleRootDir, "src/commonMain/kotlin"),
                    File(kmpModule.moduleRootDir, "src/sharedMain/kotlin"),
                ),
                buildVariant = kmpModule.buildVariant,
                buildPathInfo = kmpModule.buildPathInfo,
            )
            ProjectInfoSerializer(pathManager.ideProjectInfoFile, logger).save(
                JuggProjectInfo(
                    modules = linkedMapOf(
                        appCommonMain.name to appCommonMain,
                        appOwner.name to appOwner,
                        kmpOwner.name to kmpOwner,
                        kmpCommonMain.name to kmpCommonMain,
                    ),
                    agpR8Classpath = null,
                )
            )
        }
    }

    @Test
    fun compileComposeResourcesWithKotlin19() {
        try {
            GradleBuildHelper.switchKotlinVersion("1.9")
            assembleFixture()
            writeCommonMainIdeProjectInfo("1.9")
            val resourceFile = File(projectInfo.projectRoot, "kmpCompose/src/commonMain/composeResources/values/strings.xml")
            changeAndRevert(resourceFile, "Baseline title", "Legacy changed title") {
                val jugg = newFixtureJugg()
                jugg.dryFullCompile()
                jugg.notifyFileChanges(listOf(resourceFile) + gradleComposeGeneratedSources())
                jugg.compileChangedFiles()

                assertTrue(jugg.deployFileManager.getUncompiledFiles().isEmpty())
                assertEquals(setOf("values/strings.xml"), stagingRawAssetPaths(jugg))
                assertTrue(stagingDexPaths(jugg).any { it.endsWith("String0Kt.dex") })
                assertTrue(jugg.deployFileManager.getDeployData().overlays.any { it.name == "values/strings.xml" })
            }
        } finally {
            GradleBuildHelper.switchKotlinVersion("2.1")
            assembleFixture()
            writeCommonMainIdeProjectInfo("2.1")
        }
    }

    @Test
    fun compileComposeResourcesWithKotlin23() {
        try {
            GradleBuildHelper.switchKotlinVersion("2.3")
            assembleFixture()
            writeCommonMainIdeProjectInfo("2.3")
            val resourceFile = File(projectInfo.projectRoot, "kmpCompose/src/commonMain/composeResourcesExtended/values/strings.xml")
            changeAndRevert(resourceFile, "Baseline title", "Latest changed title") {
                val jugg = newFixtureJugg()
                jugg.dryFullCompile()
                jugg.notifyFileChanges(listOf(resourceFile))
                jugg.compileChangedFiles()

                assertTrue(jugg.deployFileManager.getUncompiledFiles().isEmpty())
                assertTrue(stagingDexPaths(jugg).any { it.contains("String0_commonMainKt") })
            }
        } finally {
            GradleBuildHelper.switchKotlinVersion("2.1")
            assembleFixture()
            writeCommonMainIdeProjectInfo("2.1")
        }
    }

    @Test
    fun compileNewComposeStringKeyAndSourceReference() {
        val resourceFile = File(
            projectInfo.projectRoot,
            "kmpCompose/src/commonMain/composeResourcesExtended/values/strings.xml",
        )
        val sourceFile = File(
            projectInfo.projectRoot,
            "kmpCompose/src/commonMain/kotlin/com/sickworm/jugg/demo/kmp/KmpComposeResourceCase.kt",
        )

        changeAndRevert(resourceFile, "</resources>", "    <string name=\"incremental_title\">Incremental title</string>\n</resources>") {
            changeAndRevert(sourceFile, "baseline_title", "incremental_title") {
                val jugg = MockJugg(
                    compileCommand = FIXTURE_COMPILE_COMMAND,
                    isIdeSynced = true,
                )
                jugg.dryFullCompile()
                jugg.notifyFileChanges(listOf(resourceFile, sourceFile))

                jugg.compileChangedFiles()

                assertTrue(jugg.deployFileManager.getUncompiledFiles().isEmpty())
                assertTrue(stagingDexPaths(jugg).any { it.endsWith("KmpComposeResourceCase.dex") })
                assertTrue(stagingDexPaths(jugg).any { it.contains("String0_commonMainKt") })
                assertTrue(gradleComposeGeneratedSources().any { it.readText().contains("incremental_title") })
                assertNoComposeGradle(jugg)
            }
        }
    }

    @Test
    fun compileChangedComposeStringValueToCvrAsset() {
        val resourceFile = File(
            projectInfo.projectRoot,
            "kmpCompose/src/commonMain/composeResourcesExtended/values/strings.xml",
        )

        changeAndRevert(resourceFile, "Baseline title", "Changed title") {
            val jugg = newFixtureJugg()
            jugg.dryFullCompile()
            jugg.notifyFileChanges(listOf(resourceFile))
            jugg.compileChangedFiles()

            assertTrue(jugg.deployFileManager.getUncompiledFiles().isEmpty())
            assertEquals(
                setOf("composeResources/com.sickworm.jugg.demo.kmp.generated.resources/values/strings.commonMain.cvr"),
                stagingAssetPaths(jugg),
            )
            assertEquals(
                setOf("assets/composeResources/com.sickworm.jugg.demo.kmp.generated.resources/values/strings.commonMain.cvr"),
                stagingRawAssetPaths(jugg),
            )
            assertNoComposeGradle(jugg)
        }
    }

    @Test
    fun compileComposeResourceWhenGradleGeneratedAccessorsAreAlsoReported() {
        val resourceFile = File(
            projectInfo.projectRoot,
            "kmpCompose/src/commonMain/composeResourcesExtended/values/strings.xml",
        )
        val generatedSources = gradleComposeGeneratedSources()
        assertTrue(generatedSources.isNotEmpty())

        changeAndRevert(resourceFile, "Baseline title", "Changed with generated accessors") {
            val jugg = newFixtureJugg()
            jugg.dryFullCompile()
            jugg.notifyFileChanges(listOf(resourceFile) + generatedSources)
            jugg.compileChangedFiles()

            val log = jugg.readLatestProjectLog()
            assertTrue(jugg.deployFileManager.getUncompiledFiles().isEmpty(), log)
            assertFalse(log.contains("defined multiple times"), log)
            assertTrue(stagingDexPaths(jugg).any { it.contains("String0") }, log)
            assertNoComposeGradle(jugg)
        }
    }

    @Test
    fun compileComposeArrayPluralDrawableFontAndFile() {
        val root = File(projectInfo.projectRoot, "kmpCompose/src/commonMain/composeResourcesExtended")
        val files = listOf(
            File(root, "values/arrays.xml") to "Alpha" to "Changed Alpha",
            File(root, "values/plurals.xml") to "%1\$d turn" to "%1\$d changed turn",
            File(root, "drawable/baseline_icon.png") to null to null,
            File(root, "font/baseline_font.ttf") to null to null,
            File(root, "files/baseline_payload.txt") to null to null,
        )
        withPatchedComposeFiles(files) { changedFiles ->
            val jugg = newFixtureJugg()
            jugg.dryFullCompile()
            jugg.notifyFileChanges(changedFiles)
            jugg.compileChangedFiles()

            assertTrue(jugg.deployFileManager.getUncompiledFiles().isEmpty())
            assertEquals(
                setOf(
                    "composeResources/com.sickworm.jugg.demo.kmp.generated.resources/values/arrays.commonMain.cvr",
                    "composeResources/com.sickworm.jugg.demo.kmp.generated.resources/values/plurals.commonMain.cvr",
                    "composeResources/com.sickworm.jugg.demo.kmp.generated.resources/drawable/baseline_icon.png",
                    "composeResources/com.sickworm.jugg.demo.kmp.generated.resources/font/baseline_font.ttf",
                    "composeResources/com.sickworm.jugg.demo.kmp.generated.resources/files/baseline_payload.txt",
                ),
                stagingAssetPaths(jugg),
            )
            assertTrue(stagingDexPaths(jugg).any { it.contains("Array0_commonMainKt") })
            assertTrue(stagingDexPaths(jugg).any { it.contains("Plurals0_commonMainKt") })
            assertNoComposeGradle(jugg)
        }
    }

    @Test
    fun compileComposeQualifiersAndCustomDirectory() {
        val commonFile = File(projectInfo.projectRoot, "kmpCompose/src/commonMain/composeResourcesExtended/values-zh-rCN/strings.xml")
        val customFile = File(projectInfo.projectRoot, "kmpCompose/src/androidMain/customComposeResources/values/android_strings.xml")
        val androidResource = File(projectInfo.projectRoot, "app/src/main/res/values/strings.xml")
        withPatchedComposeFiles(
            listOf(
                commonFile to "基线标题" to "变更标题",
                customFile to "Android baseline title" to "Android changed title",
                androidResource to "My Application" to "My Changed Application",
            ),
        ) { changedFiles ->
            val jugg = newFixtureJugg()
            jugg.dryFullCompile()
            jugg.notifyFileChanges(changedFiles)
            jugg.compileChangedFiles()

            assertTrue(jugg.deployFileManager.getUncompiledFiles().isEmpty())
            assertTrue(stagingAssetPaths(jugg).containsAll(
                setOf(
                    "composeResources/com.sickworm.jugg.demo.kmp.generated.resources/values-zh-rCN/strings.commonMain.cvr",
                    "composeResources/com.sickworm.jugg.demo.kmp.generated.resources/values/android_strings.androidMain.cvr",
                ),
            ))
            assertTrue(jugg.deployFileManager.getStagingFiles().any { it.type == CompileOutput.Type.Res })
            assertNoComposeGradle(jugg)
        }
    }

    @Test
    fun rejectInvalidComposeValuesXmlWithoutRunningGradle() {
        val resourceFile = File(projectInfo.projectRoot, "kmpCompose/src/commonMain/composeResourcesExtended/values/strings.xml")
        changeAndRevert(resourceFile, "</resources>", "<string name=\"broken\"></resources>") {
            val jugg = newFixtureJugg()
            jugg.dryFullCompile()
            jugg.notifyFileChanges(listOf(resourceFile))
            jugg.compileChangedFiles()

            assertEquals(listOf(resourceFile.canonicalFile), jugg.deployFileManager.getUncompiledFiles().map { it.file.canonicalFile })
            assertTrue(jugg.readLatestProjectLog().contains(resourceFile.absolutePath))
            assertNoComposeGradle(jugg)
        }
    }

    @Test
    fun compileChangedCommonExpectWithAndroidActual() {
        val common = kmpSource("commonMain", "PlatformLabel.kt")
        val actual = kmpSource("androidMain", "PlatformLabel.android.kt")

        changeAndRevert(common, ":baseline", ":common changed") {
            val jugg = compileKmpChanges(common)

            assertKmpCompileSuccess(jugg, common, actual)
            assertTrue(stagingDexPaths(jugg).any { it.endsWith("/PlatformLabelKt.dex") })
            assertTrue(stagingDexPaths(jugg).any { it.endsWith("/PlatformLabel.dex") })
            assertNoComposeGradle(jugg)
        }
    }

    @Test
    fun compileChangedAndroidActualWithCommonExpect() {
        val common = kmpSource("commonMain", "PlatformLabel.kt")
        val actual = kmpSource("androidMain", "PlatformLabel.android.kt")

        changeAndRevert(actual, "\"Android\"", "\"Android changed\"") {
            val jugg = compileKmpChanges(actual)

            assertKmpCompileSuccess(jugg, common, actual)
            assertTrue(stagingDexPaths(jugg).any { it.endsWith("/PlatformLabel.dex") })
            assertNoComposeGradle(jugg)
        }
    }

    @Test
    fun compileChangedExpectAndActualTogether() {
        val common = kmpSource("commonMain", "PlatformLabel.kt")
        val actual = kmpSource("androidMain", "PlatformLabel.android.kt")

        withPatchedKotlinFiles(
            common to common.readText().replace(":baseline", ":both changed"),
            actual to actual.readText().replace("\"Android\"", "\"Android both changed\""),
        ) {
            val jugg = compileKmpChanges(common, actual)

            assertKmpCompileSuccess(jugg, common, actual)
            assertNoComposeGradle(jugg)
        }
    }

    @Test
    fun compileNewExpectActualApiCalledByApp() {
        val common = kmpSource("commonMain", "IncrementalPlatformApi.kt")
        val actual = kmpSource("androidMain", "DifferentAndroidIncrementalApi.kt")
        val app = File(projectInfo.projectRoot, "app/src/main/java/com/example/myapplication/MainActivity.kt")
        val commonSource = """
            package com.sickworm.jugg.demo.kmp

            expect fun incrementalPlatformValue(): String
        """.trimIndent()
        val actualSource = """
            package com.sickworm.jugg.demo.kmp

            actual fun incrementalPlatformValue(): String = "incremental"
        """.trimIndent()
        val appSource = app.readText().replace(
            "Log.i(BENCHMARK_LOG_TAG, BENCHMARK_LOG_MARKER)",
            """Log.i(BENCHMARK_LOG_TAG, BENCHMARK_LOG_MARKER)
        Log.i("KmpBusiness", com.sickworm.jugg.demo.kmp.incrementalPlatformValue())""",
        )

        withPatchedKotlinFiles(common to commonSource, actual to actualSource, app to appSource) {
            val jugg = compileKmpChanges(common, actual, app)

            assertKmpCompileSuccess(jugg, common, actual)
            assertTrue(stagingDexPaths(jugg).any { it.endsWith("/DifferentAndroidIncrementalApiKt.dex") })
            assertTrue(stagingDexPaths(jugg).any { it.endsWith("/MainActivity.dex") })
            assertNoComposeGradle(jugg)

            changeAndRevert(common, "expect fun", "// cache expect edge\nexpect fun") {
                assertKmpCompileSuccess(compileKmpChanges(common), common, actual)
            }
            changeAndRevert(actual, "\"incremental\"", "\"incremental cache edge\"") {
                assertKmpCompileSuccess(compileKmpChanges(actual), common, actual)
            }
        }
    }

    @Test
    fun compileCommonSourceUsingBaselineCommonHelper() {
        val common = kmpSource("commonMain", "PlatformLabel.kt")
        val actual = kmpSource("androidMain", "PlatformLabel.android.kt")
        val helper = kmpSource("commonMain", "CommonPlatformHelper.kt")

        changeAndRevert(common, ":baseline", ":classpath changed") {
            val jugg = compileKmpChanges(common)

            assertKmpCompileSuccess(jugg, common, actual)
            assertFalse(jugg.readLatestProjectLog().contains(helper.absolutePath))
            assertNoComposeGradle(jugg)
        }
    }

    @Test
    fun compileOrdinaryCommonSourceWithoutExpectActual() {
        val helper = kmpSource("commonMain", "CommonPlatformHelper.kt")

        changeAndRevert(helper, "\"common\"", "\"ordinary changed\"") {
            val jugg = compileKmpChanges(helper)

            assertTrue(jugg.deployFileManager.getUncompiledFiles().isEmpty(), jugg.readLatestProjectLog())
            assertTrue(stagingDexPaths(jugg).any { it.endsWith("/CommonPlatformHelperKt.dex") })
            assertFalse(jugg.readLatestProjectLog().contains("-Xcommon-sources="))
            assertNoComposeGradle(jugg)
        }
    }

    @Test
    fun compileVirtualCommonSourceUsingTypealiasFromIdeKnownKmpDependency() {
        val source = File(
            projectInfo.projectRoot,
            "app/src/main/java/com/example/myapplication/CrossModuleLogConsumer.kt",
        )
        try {
            writeCrossModuleIdeProjectInfo()
            changeAndRevert(source, "baseline", "changed") {
                val jugg = compileKmpChanges(source)
                val log = jugg.readLatestProjectLog()

                assertTrue(jugg.deployFileManager.getUncompiledFiles().isEmpty(), log)
                assertTrue(stagingDexPaths(jugg).any { it.endsWith("/CrossModuleLogConsumerKt.dex") }, log)
                assertFalse(log.contains("-Xcommon-sources="), log)
                assertNoComposeGradle(jugg)
            }
        } finally {
            writeCommonMainIdeProjectInfo("2.1")
        }
    }

    @Test
    fun compileCommonSourceWithHiddenFromObjCRequiringOptIn() {
        val common = kmpSource("commonMain", "ObjCRefinementCase.kt")
        val actual = kmpSource("androidMain", "ObjCRefinementCase.android.kt")

        changeAndRevert(common, "\"objc-baseline:", "\"objc-changed:") {
            val jugg = compileKmpChanges(common)
            val log = jugg.readLatestProjectLog()

            assertKmpCompileSuccess(jugg, common, actual)
            // The fixture only compiles when the invocation carries the module level opt-in argument.
            assertTrue(log.contains("-opt-in=kotlin.experimental.ExperimentalObjCRefinement"), log)
            assertTrue(stagingDexPaths(jugg).any { it.endsWith("/ObjCRefinementCaseKt.dex") }, log)
            assertNoComposeGradle(jugg)
        }
    }

    @Test
    fun compileIntermediateSharedMainActual() {
        val common = kmpSource("commonMain", "SharedPlatformLabel.kt")
        val sharedActual = kmpSource("sharedMain", "SharedPlatformLabel.shared.kt")

        changeAndRevert(sharedActual, "\"Shared Android\"", "\"Shared changed\"") {
            val jugg = compileKmpChanges(sharedActual)

            assertKmpCompileSuccess(jugg, common, sharedActual)
            val log = jugg.readLatestProjectLog()
            val commonSourcesArg = log.lineSequence().firstOrNull { it.contains("-Xcommon-sources=") }.orEmpty()
            assertTrue(commonSourcesArg.contains(common.absolutePath), commonSourcesArg)
            assertTrue(commonSourcesArg.contains(sharedActual.absolutePath), commonSourcesArg)
            assertTrue(stagingDexPaths(jugg).any { it.endsWith("/SharedPlatformLabel.dex") })
            assertNoComposeGradle(jugg)
        }
    }

    @Test
    fun keepKotlinCompilerFailureForNewExpectWithoutActual() {
        val common = kmpSource("commonMain", "OneSidedIncrementalApi.kt")
        val source = """
            package com.sickworm.jugg.demo.kmp

            expect fun oneSidedIncrementalValue(): String
        """.trimIndent()

        withPatchedKotlinFiles(common to source) {
            val jugg = compileKmpChanges(common)
            val log = jugg.readLatestProjectLog()

            assertEquals(listOf(common.canonicalFile), jugg.deployFileManager.getUncompiledFiles().map { it.file.canonicalFile })
            assertTrue(log.contains("oneSidedIncrementalValue") || log.contains("has no actual"), log)
            assertFalse(stagingDexPaths(jugg).any { it.endsWith("/OneSidedIncrementalApiKt.dex") })
            assertNoComposeGradle(jugg)
        }
    }

    @Test
    fun keepKotlinCompilerFailureWhenComplementaryCacheIsMissing() {
        val actual = kmpSource("androidMain", "PlatformLabel.android.kt")
        val cacheDir = File(
            projectInfo.projectRoot,
            "build/kmpCompose/kotlin/compileDebugKotlinAndroid/cacheable/caches-jvm/jvm/kotlin",
        )
        val backupDir = File(cacheDir.parentFile, "kotlin.jugg-test-backup")
        check(cacheDir.exists()) { "Kotlin complementary cache is missing before the test: $cacheDir" }
        check(!backupDir.exists()) { "Kotlin complementary cache backup already exists: $backupDir" }
        check(cacheDir.renameTo(backupDir)) { "Failed to move Kotlin complementary cache for the test" }
        try {
            changeAndRevert(actual, "\"Android\"", "\"Android without cache\"") {
                val jugg = compileKmpChanges(actual)
                val log = jugg.readLatestProjectLog()

                assertEquals(listOf(actual.canonicalFile), jugg.deployFileManager.getUncompiledFiles().map { it.file.canonicalFile })
                assertTrue(log.contains("actual") || log.contains("multiplatform"), log)
                assertFalse(stagingDexPaths(jugg).any { it.endsWith("/PlatformLabel.dex") })
                assertNoComposeGradle(jugg)
            }
        } finally {
            check(backupDir.renameTo(cacheDir)) { "Failed to restore Kotlin complementary cache after the test" }
        }
    }

    @Test
    fun keepComplementaryCacheAfterFailedCompilation() {
        val common = kmpSource("commonMain", "PlatformLabel.kt")
        val actual = kmpSource("androidMain", "PlatformLabel.android.kt")

        changeAndRevert(common, "expect object PlatformLabel", "expect object PlatformLabel : MissingType") {
            val failed = compileKmpChanges(common)
            assertEquals(
                listOf(common.canonicalFile),
                failed.deployFileManager.getUncompiledFiles().map { it.file.canonicalFile },
            )
        }
        changeAndRevert(actual, "\"Android\"", "\"Android after failed compile\"") {
            assertKmpCompileSuccess(compileKmpChanges(actual), common, actual)
        }
    }

    @Test
    fun compileBusinessExpectActualWithKotlin19() {
        compileBusinessExpectActualWithVersion("1.9")
    }

    @Test
    fun compileBusinessExpectActualWithKotlin23() {
        compileBusinessExpectActualWithVersion("2.3")
    }

    private fun newFixtureJugg() = MockJugg(
        compileCommand = FIXTURE_COMPILE_COMMAND,
        isIdeSynced = true,
    )

    private fun compileKmpChanges(vararg files: File): MockJugg {
        val jugg = newFixtureJugg()
        jugg.dryFullCompile()
        jugg.notifyFileChanges(files.toList())
        jugg.compileChangedFiles()
        return jugg
    }

    private fun compileBusinessExpectActualWithVersion(version: String) {
        try {
            GradleBuildHelper.switchKotlinVersion(version)
            assembleFixture()
            writeCommonMainIdeProjectInfo(version)
            val common = kmpSource("commonMain", "PlatformLabel.kt")
            val actual = kmpSource("androidMain", "PlatformLabel.android.kt")

            changeAndRevert(common, ":baseline", ":$version common") {
                val jugg = compileKmpChanges(common)
                assertKmpCompileSuccess(jugg, common, actual)
                assertNoComposeGradle(jugg)
            }
            changeAndRevert(actual, "\"Android\"", "\"$version Android\"") {
                val jugg = compileKmpChanges(actual)
                assertKmpCompileSuccess(jugg, common, actual)
                assertNoComposeGradle(jugg)
            }
        } finally {
            GradleBuildHelper.switchKotlinVersion("2.1")
            assembleFixture()
            writeCommonMainIdeProjectInfo("2.1")
        }
    }

    private fun kmpSource(sourceSet: String, fileName: String): File = File(
        projectInfo.projectRoot,
        "kmpCompose/src/$sourceSet/kotlin/com/sickworm/jugg/demo/kmp/$fileName",
    )

    private fun gradleComposeGeneratedSources(): List<File> {
        val gradleProjectInfo = ProjectInfoSerializer(pathManager.gradleProjectInfoFile, logger).load()
            ?: error("KMP Compose Gradle project info was not generated")
        val module = gradleProjectInfo.modules["kmpCompose"]
            ?: error("kmpCompose module was not found in Gradle project info")
        return module.buildPathInfo.composeResourceGeneratedSourcePath.walkTopDown().asSequence()
            .filter { it.isFile && it.extension == "kt" }
            .toList()
    }

    private fun assertKmpCompileSuccess(jugg: MockJugg, vararg expectedSources: File) {
        val log = jugg.readLatestProjectLog()
        assertTrue(jugg.deployFileManager.getUncompiledFiles().isEmpty(), log)
        assertTrue(log.contains("-Xmulti-platform"), log)
        assertTrue(log.contains("-Xcommon-sources="), log)
        expectedSources.forEach { source ->
            val relativePath = source.relativeTo(projectInfo.projectRoot).path.replace('\\', '/')
            assertTrue(
                log.contains(source.absolutePath) || log.contains(relativePath),
                "Missing ${source.absolutePath}:\n$log",
            )
        }
        val outputs = jugg.deployFileManager.getStagingFiles().filter {
            it.type == CompileOutput.Type.Dex && it.relativeFile.path.contains("com/sickworm/jugg/demo/kmp")
        }
        val apkPaths = jugg.compileContextManager.compileContext.apkInfos
            .flatMap { apk -> apk.files.map { it.apkFile.path } }
            .toSet()
        assertTrue(outputs.isNotEmpty(), log)
        assertTrue(outputs.all { output ->
            output.apkPath in apkPaths || output.targetApkPaths.any(apkPaths::contains)
        })
    }

    private fun stagingDexPaths(jugg: MockJugg): Set<String> = jugg.deployFileManager.getStagingFiles()
        .filter { it.type == CompileOutput.Type.Dex }
        .map { it.relativeFile.path.replace('\\', '/') }
        .toSet()

    private fun stagingAssetPaths(jugg: MockJugg): Set<String> = jugg.deployFileManager.getStagingFiles()
        .filter { it.type == CompileOutput.Type.Asset }
        .map { it.relativeFile.path.replace('\\', '/').substringAfter("assets/") }
        .toSet()

    private fun stagingRawAssetPaths(jugg: MockJugg): Set<String> = jugg.deployFileManager.getStagingFiles()
        .filter { it.type == CompileOutput.Type.Asset }
        .map { it.relativeFile.path.replace('\\', '/') }
        .toSet()

    private fun assertNoComposeGradle(jugg: MockJugg) {
        val log = jugg.readLatestProjectLog()
        assertFalse(log.contains("./gradlew"), log)
        assertFalse(log.contains("generateComposeResClass"), log)
        assertFalse(log.contains("generateResourceAccessors"), log)
        assertFalse(log.contains("prepareComposeResources"), log)
    }

    private fun withPatchedKotlinFiles(vararg patches: Pair<File, String>, block: () -> Unit) {
        val backups = patches.associate { (file, _) -> file to file.takeIf(File::exists)?.readBytes() }
        try {
            patches.forEach { (file, content) ->
                file.parentFile?.mkdirs()
                file.writeText(content)
            }
            block()
        } finally {
            backups.forEach { (file, content) ->
                if (content == null) file.delete() else file.writeBytes(content)
            }
            val addedFiles = backups.filterValues { it == null }.keys
            if (addedFiles.isNotEmpty()) {
                val relativePaths = addedFiles.map { it.relativeTo(projectInfo.projectRoot).path }
                val process = ProcessBuilder(
                    listOf("git", "update-index", "--force-remove", "--") + relativePaths,
                ).directory(projectInfo.projectRoot).start()
                check(process.waitFor() == 0) { process.errorStream.bufferedReader().readText() }
            }
        }
    }

    private fun withPatchedComposeFiles(
        patches: List<Pair<Pair<File, String?>, String?>>,
        block: (List<File>) -> Unit,
    ) {
        val backups = patches.associate { (fileAndOld, _) -> fileAndOld.first to fileAndOld.first.readBytes() }
        try {
            patches.forEach { (fileAndOld, newContent) ->
                val (file, oldContent) = fileAndOld
                if (oldContent == null) file.appendBytes(byteArrayOf(0))
                else file.writeText(file.readText().replace(oldContent, newContent!!))
            }
            block(patches.map { it.first.first })
        } finally {
            backups.forEach { (file, bytes) -> file.writeBytes(bytes) }
        }
    }
}
