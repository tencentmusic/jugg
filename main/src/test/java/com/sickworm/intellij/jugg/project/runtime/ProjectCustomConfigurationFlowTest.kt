package com.sickworm.intellij.jugg.project.runtime

import com.intellij.openapi.Disposable
import com.intellij.openapi.util.Disposer
import com.sickworm.intellij.jugg.compiler.CompileFile
import com.sickworm.intellij.jugg.compiler.CompileResult
import com.sickworm.intellij.jugg.compiler.CompileTask
import com.sickworm.intellij.jugg.compiler.ICompileContext
import com.sickworm.intellij.jugg.compiler.ICompiler
import com.sickworm.intellij.jugg.compiler.context.CompileContextManager
import com.sickworm.intellij.jugg.compiler.custom.CustomCompilerManager
import com.sickworm.intellij.jugg.compiler.custom.ICompilerCreator
import com.sickworm.intellij.jugg.deploy.IDeployHistoryManager
import com.sickworm.intellij.jugg.mock.TestGlobal
import com.sickworm.intellij.jugg.project.change.IFileChangesHandler
import com.sickworm.intellij.jugg.server.JuggServer
import com.sickworm.intellij.jugg.server.protocols.CustomCompilerInfo
import com.sickworm.intellij.jugg.server.protocols.ModuleCustomConfig
import com.sickworm.intellij.jugg.server.protocols.ProjectCustomConfig
import com.sickworm.intellij.jugg.server.protocols.ServerRule
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mockito.kotlin.any
import org.mockito.kotlin.clearInvocations
import org.mockito.kotlin.doAnswer
import org.mockito.kotlin.doNothing
import org.mockito.kotlin.doThrow
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import java.io.File
import java.security.MessageDigest
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import javax.tools.ToolProvider

/** Verifies the project custom-config lifecycle across all runtime collaborators. */
class ProjectCustomConfigurationFlowTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun `default update applies immediately while local config keeps priority`() {
        val configDir = temporaryFolder.newFolder("config")
        val defaultConfig = config("default")
        val localConfig = config("local")
        val juggServer = mock<JuggServer>()
        val fileChangesHandler = mock<IFileChangesHandler>()
        val deployHistoryManager = mock<IDeployHistoryManager>()
        val compileContextManager = mock<CompileContextManager>()
        val customCompilerManager = mock<CustomCompilerManager>()
        val manager = ProjectCustomConfigManager(configDir, TestGlobal.logger, juggServer, fileChangesHandler, deployHistoryManager, compileContextManager, customCompilerManager)

        assertTrue(manager.updateDefaultConfig(defaultConfig))
        verifyApplied(defaultConfig, juggServer, fileChangesHandler, deployHistoryManager, compileContextManager, customCompilerManager)

        clearInvocations(juggServer, fileChangesHandler, deployHistoryManager, compileContextManager, customCompilerManager)
        configDir.resolve("custom_config.json").writeText(com.google.gson.Gson().toJson(localConfig))
        assertTrue(manager.refresh())
        verifyApplied(localConfig, juggServer, fileChangesHandler, deployHistoryManager, compileContextManager, customCompilerManager)

        clearInvocations(juggServer, fileChangesHandler, deployHistoryManager, compileContextManager, customCompilerManager)
        configDir.resolve("custom_config.json").delete()
        assertTrue(manager.refresh())
        verifyApplied(defaultConfig, juggServer, fileChangesHandler, deployHistoryManager, compileContextManager, customCompilerManager)
    }

    @Test
    fun `failed config apply retries unchanged config`() {
        val configDir = temporaryFolder.newFolder("retry_config")
        val config = config("retry")
        val fileChangesHandler = mock<IFileChangesHandler>()
        doThrow(IllegalStateException("first apply failed")).doNothing().whenever(fileChangesHandler).updateBuildFileRules(config.buildFileRules, listOf(":retry"))
        val manager = ProjectCustomConfigManager(configDir, TestGlobal.logger, mock(), fileChangesHandler, mock(), mock(), mock())
        configDir.resolve("custom_config.json").writeText(com.google.gson.Gson().toJson(config))

        assertFalse(manager.refresh())
        assertTrue(manager.refresh())

        verify(fileChangesHandler, times(2)).updateBuildFileRules(config.buildFileRules, listOf(":retry"))
    }

    @Test
    fun `custom compiler config change disposes old compiler and loads replacement`() {
        val projectDir = temporaryFolder.newFolder("project")
        val configDir = temporaryFolder.newFolder("compiler_config")
        val customCompilerDir = temporaryFolder.newFolder("compiler_cache")
        val firstJar = createServiceJar("first.jar", FirstCompilerCreator::class.java.name)
        val secondJar = createServiceJar("second.jar", SecondCompilerCreator::class.java.name)
        val juggServer = mock<JuggServer>()
        val customCompilerManager = CustomCompilerManager(projectDir, customCompilerDir, juggServer, TestGlobal.logger)
        val manager = ProjectCustomConfigManager(configDir, TestGlobal.logger, juggServer, mock(), mock(), mock(), customCompilerManager)
        val configFile = File(configDir, "custom_config.json")
        configFile.writeText(com.google.gson.Gson().toJson(config("first", CustomCompilerInfo(firstJar.name, firstJar.absolutePath, firstJar.md5()))))
        manager.refresh()
        customCompilerManager.init(mock<ICompileContext>())
        assertTrue(customCompilerManager.getCustomCompilers().single() is FirstCompiler)

        configFile.writeText(com.google.gson.Gson().toJson(config("second", CustomCompilerInfo(secondJar.name, secondJar.absolutePath, secondJar.md5()))))
        configFile.setLastModified(System.currentTimeMillis() + 2_000L)
        manager.refresh()

        assertTrue(FirstCompilerCreator.lastCompiler!!.disposed)
        assertTrue(customCompilerManager.getCustomCompilers().single() is SecondCompiler)
        customCompilerManager.close()
        assertTrue(SecondCompilerCreator.lastCompiler!!.disposed)
    }

    @Test
    fun `cached http custom compiler refresh keeps live compiler classloader and local jar`() {
        val projectDir = temporaryFolder.newFolder("cached_http_project")
        val configDir = temporaryFolder.newFolder("cached_http_config")
        val customCompilerDir = temporaryFolder.newFolder("cached_http_cache")
        val cachedHttpJar = createIsolatedServiceJar(
            targetFile = File(customCompilerDir, "cached-http.jar"),
            simpleClassName = "CachedHttpCompilerCreator",
            markerResource = "cached-http-marker.txt",
        )
        val localJar = createServiceJar("local-companion.jar", SecondCompilerCreator::class.java.name)
        val pendingDownloads = mutableListOf<suspend CoroutineScope.() -> Unit>()
        val juggServer = mock<JuggServer>()
        doAnswer { invocation ->
            @Suppress("UNCHECKED_CAST")
            pendingDownloads.add(invocation.getArgument<suspend CoroutineScope.() -> Unit>(0))
            Unit
        }.whenever(juggServer).launchSafe(any())

        val customCompilerManager = CustomCompilerManager(projectDir, customCompilerDir, juggServer, TestGlobal.logger)
        val manager = ProjectCustomConfigManager(configDir, TestGlobal.logger, juggServer, mock(), mock(), mock(), customCompilerManager)
        val configs = listOf(
            CustomCompilerInfo(cachedHttpJar.name, "https://example.com/${cachedHttpJar.name}", cachedHttpJar.md5()),
            CustomCompilerInfo(localJar.name, localJar.absolutePath, localJar.md5()),
        )
        val configFile = File(configDir, "custom_config.json")
        configFile.writeText(com.google.gson.Gson().toJson(config("cached", configs)))

        assertTrue(manager.refresh())
        customCompilerManager.init(mock<ICompileContext>())
        val loadedBefore = customCompilerManager.getCustomCompilers()
        assertEquals(2, loadedBefore.size)
        val remoteCompiler = loadedBefore[0] as TestCompiler
        val localCompiler = loadedBefore[1] as TestCompiler
        val liveClassLoader = remoteCompiler.javaClass.classLoader
        assertNotNull(liveClassLoader.getResource("cached-http-marker.txt"))

        // Run the scheduled background download task while compilers are live.
        runPendingDownloads(pendingDownloads)
        // Re-apply identical config and run any scheduled download task as well.
        customCompilerManager.updateCustomCompilers(configs)
        runPendingDownloads(pendingDownloads)

        assertFalse("Cached HTTP compiler must not be disposed mid-compile", remoteCompiler.disposed)
        assertFalse("Local compiler must not be disposed mid-compile", localCompiler.disposed)
        assertNotNull(
            "Live compiler URLClassLoader must stay open when cached HTTP JAR is unchanged",
            liveClassLoader.getResource("cached-http-marker.txt"),
        )
        val loadedAfter = customCompilerManager.getCustomCompilers()
        assertEquals("Local custom compiler JAR must not be dropped", 2, loadedAfter.size)
        assertSame(remoteCompiler, loadedAfter[0])
        assertSame(localCompiler, loadedAfter[1])
        verify(juggServer, never()).downloadFile(any(), any())

        customCompilerManager.close()
        assertTrue(remoteCompiler.disposed)
        assertTrue(localCompiler.disposed)
        assertNull(liveClassLoader.getResource("cached-http-marker.txt"))
    }

    @Test
    fun `missing http custom compiler download reloads only on valid download and preserves local jar`() {
        val projectDir = temporaryFolder.newFolder("download_http_project")
        val customCompilerDir = temporaryFolder.newFolder("download_http_cache")
        val stagingDir = temporaryFolder.newFolder("download_http_staging")
        val localJar = createServiceJar("local-base.jar", SecondCompilerCreator::class.java.name)
        val remoteJarSource = createIsolatedServiceJar(
            targetFile = File(stagingDir, "remote-new.jar"),
            simpleClassName = "DownloadedHttpCompilerCreator",
            markerResource = "downloaded-http-marker.txt",
        )
        val pendingDownloads = mutableListOf<suspend CoroutineScope.() -> Unit>()
        val juggServer = mock<JuggServer>()
        doAnswer { invocation ->
            @Suppress("UNCHECKED_CAST")
            pendingDownloads.add(invocation.getArgument<suspend CoroutineScope.() -> Unit>(0))
            Unit
        }.whenever(juggServer).launchSafe(any())

        val customCompilerManager = CustomCompilerManager(projectDir, customCompilerDir, juggServer, TestGlobal.logger)
        val configs = listOf(
            CustomCompilerInfo(localJar.name, localJar.absolutePath, localJar.md5()),
            CustomCompilerInfo(remoteJarSource.name, "https://example.com/${remoteJarSource.name}", remoteJarSource.md5()),
        )
        customCompilerManager.updateCustomCompilers(configs)
        customCompilerManager.init(mock<ICompileContext>())
        val initialCompilers = customCompilerManager.getCustomCompilers()
        assertEquals(1, initialCompilers.size)
        val initialLocalCompiler = initialCompilers.single() as TestCompiler

        // First attempt downloads corrupted bytes (MD5 mismatch): live local compiler must stay intact.
        doAnswer { invocation ->
            val target = invocation.getArgument<File>(1)
            target.parentFile?.mkdirs()
            target.writeBytes("corrupted-jar".toByteArray())
            Unit
        }.whenever(juggServer).downloadFile(any(), any())
        runPendingDownloads(pendingDownloads)

        assertFalse("MD5-mismatched download must not dispose live compiler", initialLocalCompiler.disposed)
        assertSame(initialLocalCompiler, customCompilerManager.getCustomCompilers().single())

        // Second attempt downloads the valid JAR: manager reloads with both local and downloaded HTTP JARs.
        doAnswer { invocation ->
            val target = invocation.getArgument<File>(1)
            target.parentFile?.mkdirs()
            remoteJarSource.copyTo(target, overwrite = true)
            Unit
        }.whenever(juggServer).downloadFile(any(), any())
        customCompilerManager.updateCustomCompilers(configs)
        runPendingDownloads(pendingDownloads)

        assertTrue("Old compiler should be disposed after valid download updates JAR set", initialLocalCompiler.disposed)
        val reloadedCompilers = customCompilerManager.getCustomCompilers()
        assertEquals("Reload after HTTP download must preserve local JAR and include downloaded JAR", 2, reloadedCompilers.size)
        assertTrue(reloadedCompilers[0] is SecondCompiler)
        assertNotNull(reloadedCompilers[1].javaClass.classLoader.getResource("downloaded-http-marker.txt"))

        customCompilerManager.close()
    }

    @Test
    fun `disposing custom compiler failure still closes classloader and resets state`() {
        val projectDir = temporaryFolder.newFolder("throwing_dispose_project")
        val customCompilerDir = temporaryFolder.newFolder("throwing_dispose_cache")
        val throwingJar = createIsolatedServiceJar(
            targetFile = File(temporaryFolder.newFolder("throwing_jar_dir"), "throwing-dispose.jar"),
            simpleClassName = "ThrowingDisposeCompilerCreator",
            markerResource = "throwing-dispose-marker.txt",
            throwOnDispose = true,
        )
        val juggServer = mock<JuggServer>()
        val customCompilerManager = CustomCompilerManager(projectDir, customCompilerDir, juggServer, TestGlobal.logger)
        val config = CustomCompilerInfo(throwingJar.name, throwingJar.absolutePath, throwingJar.md5())

        customCompilerManager.updateCustomCompilers(listOf(config))
        customCompilerManager.init(mock<ICompileContext>())
        val firstCompiler = customCompilerManager.getCustomCompilers().single() as TestCompiler
        val firstLoader = firstCompiler.javaClass.classLoader
        assertNotNull(firstLoader.getResource("throwing-dispose-marker.txt"))

        // Re-initializing while dispose() throws must still close the old URLClassLoader and reset state.
        assertThrows(IllegalStateException::class.java) {
            customCompilerManager.init(mock<ICompileContext>())
        }
        assertNull(
            "URLClassLoader must be closed even when Disposer.dispose() throws",
            firstLoader.getResource("throwing-dispose-marker.txt"),
        )
        val reloadedCompiler = customCompilerManager.getCustomCompilers().single() as TestCompiler
        assertNotSame(
            "Subsequent getCustomCompilers() must reload a fresh compiler instead of returning the stale disposed instance",
            firstCompiler,
            reloadedCompiler,
        )
        val secondLoader = reloadedCompiler.javaClass.classLoader
        assertNotNull(secondLoader.getResource("throwing-dispose-marker.txt"))

        // Closing while dispose() throws must still close the URLClassLoader and clear manager state.
        assertThrows(IllegalStateException::class.java) {
            customCompilerManager.close()
        }
        assertNull(
            "URLClassLoader must be closed during close() even when Disposer.dispose() throws",
            secondLoader.getResource("throwing-dispose-marker.txt"),
        )
        assertTrue(
            "getCustomCompilers() must return empty after close() even when dispose() threw",
            customCompilerManager.getCustomCompilers().isEmpty(),
        )
    }

    private fun runPendingDownloads(pendingDownloads: MutableList<suspend CoroutineScope.() -> Unit>) {
        runBlocking {
            val tasks = pendingDownloads.toList()
            pendingDownloads.clear()
            tasks.forEach { it() }
        }
    }

    private fun verifyApplied(
        config: ProjectCustomConfig,
        juggServer: JuggServer,
        fileChangesHandler: IFileChangesHandler,
        deployHistoryManager: IDeployHistoryManager,
        compileContextManager: CompileContextManager,
        customCompilerManager: CustomCompilerManager,
    ) {
        val moduleCustomConfigs = config.moduleCustomConfigs!!
        verify(juggServer).updateServer(config.servers)
        verify(fileChangesHandler).updateBuildFileRules(config.buildFileRules, moduleCustomConfigs.map { it.moduleStdPath })
        verify(deployHistoryManager).updateDontFilterIgnoredFileRules(config.dontFilterIgnoredFileRules)
        verify(compileContextManager).updateCustomClasspath(moduleCustomConfigs)
        verify(customCompilerManager).updateCustomCompilers(config.customCompilers)
    }

    private fun config(name: String, customCompilerInfo: CustomCompilerInfo = CustomCompilerInfo("$name.jar", "libs/$name.jar", "md5")): ProjectCustomConfig {
        return config(name, listOf(customCompilerInfo))
    }

    private fun config(name: String, customCompilers: List<CustomCompilerInfo>): ProjectCustomConfig {
        return ProjectCustomConfig(
            servers = listOf(ServerRule("https://$name.example.com", null)),
            buildFileList = emptyList(),
            buildFileRules = listOf("$name.gradle"),
            dontFilterIgnoredFileRules = listOf("$name/**"),
            moduleCustomConfigs = listOf(ModuleCustomConfig(":$name", listOf("libs/$name.jar"), emptyList(), false)),
            customCompilers = customCompilers,
            embeddedApksSearchRules = listOf("assets/$name.apk"),
        )
    }

    private fun createServiceJar(name: String, creatorName: String): File {
        val file = temporaryFolder.newFile(name)
        JarOutputStream(file.outputStream()).use { output ->
            output.putNextEntry(JarEntry("META-INF/services/${ICompilerCreator::class.java.name}"))
            output.write(creatorName.toByteArray())
            output.closeEntry()
        }
        return file
    }

    /**
     * Compiles an ICompilerCreator class outside the test classpath so ServiceLoader loads it via
     * CustomCompilerManager's child URLClassLoader.
     */
    private fun createIsolatedServiceJar(
        targetFile: File,
        simpleClassName: String,
        markerResource: String,
        throwOnDispose: Boolean = false,
    ): File {
        val packageName = "com.sickworm.intellij.jugg.project.runtime.isolated"
        val fqcn = "$packageName.$simpleClassName"
        val workDir = temporaryFolder.newFolder("compile_$simpleClassName")
        val srcFile = File(workDir, "src/${packageName.replace('.', '/')}/$simpleClassName.java")
        val classesDir = File(workDir, "classes").apply { mkdirs() }
        srcFile.parentFile.mkdirs()
        val disposeBody = if (throwOnDispose) {
            """
                super.dispose();
                throw new IllegalStateException("dispose failed");
            """.trimIndent()
        } else {
            "super.dispose();"
        }
        srcFile.writeText(
            """
            package $packageName;

            import com.intellij.openapi.Disposable;
            import com.intellij.openapi.util.Disposer;
            import com.sickworm.intellij.jugg.compiler.ICompileContext;
            import com.sickworm.intellij.jugg.compiler.ICompiler;
            import com.sickworm.intellij.jugg.compiler.custom.ICompilerCreator;
            import com.sickworm.intellij.jugg.project.runtime.ProjectCustomConfigurationFlowTest;

            public class $simpleClassName implements ICompilerCreator {
                @Override
                public ICompiler create(ICompileContext context, Disposable parent) {
                    ProjectCustomConfigurationFlowTest.TestCompiler compiler =
                            new ProjectCustomConfigurationFlowTest.TestCompiler() {
                                @Override
                                public void dispose() {
                                    $disposeBody
                                }
                            };
                    Disposer.register(parent, compiler);
                    return compiler;
                }
            }
            """.trimIndent()
        )
        val javac = checkNotNull(ToolProvider.getSystemJavaCompiler()) { "System Java compiler is required for test" }
        val exitCode = javac.run(
            null,
            null,
            null,
            "-cp",
            System.getProperty("java.class.path"),
            "-d",
            classesDir.absolutePath,
            srcFile.absolutePath,
        )
        assertEquals("Failed to compile isolated custom compiler class $fqcn", 0, exitCode)

        targetFile.parentFile?.mkdirs()
        JarOutputStream(targetFile.outputStream()).use { output ->
            classesDir.walkTopDown().filter { it.isFile }.forEach { classFile ->
                val entryName = classFile.relativeTo(classesDir).invariantSeparatorsPath
                output.putNextEntry(JarEntry(entryName))
                output.write(classFile.readBytes())
                output.closeEntry()
            }
            output.putNextEntry(JarEntry("META-INF/services/${ICompilerCreator::class.java.name}"))
            output.write(fqcn.toByteArray())
            output.closeEntry()
            output.putNextEntry(JarEntry(markerResource))
            output.write("ok".toByteArray())
            output.closeEntry()
        }
        return targetFile
    }

    private fun File.md5(): String {
        val digest = MessageDigest.getInstance("MD5").digest(readBytes())
        return digest.joinToString("") { "%02x".format(it) }
    }

    class FirstCompilerCreator : ICompilerCreator {
        override fun create(context: ICompileContext, parent: Disposable): ICompiler {
            return FirstCompiler().also {
                lastCompiler = it
                Disposer.register(parent, it)
            }
        }

        companion object {
            var lastCompiler: FirstCompiler? = null
        }
    }

    class SecondCompilerCreator : ICompilerCreator {
        override fun create(context: ICompileContext, parent: Disposable): ICompiler {
            return SecondCompiler().also {
                lastCompiler = it
                Disposer.register(parent, it)
            }
        }

        companion object {
            var lastCompiler: SecondCompiler? = null
        }
    }

    class FirstCompiler : TestCompiler()

    class SecondCompiler : TestCompiler()

    abstract class TestCompiler : ICompiler {
        var disposed = false
        override val supportedTypes: List<CompileFile.Type> = emptyList()
        override fun compile(task: CompileTask): CompileResult = CompileResult(task, emptyList(), emptyList())
        override fun dispose() {
            disposed = true
        }
    }
}
