package com.sickworm.intellij.jugg.compiler.source.kotlin

import com.intellij.openapi.diagnostic.Logger
import com.sickworm.intellij.jugg.compiler.*
import com.sickworm.intellij.jugg.project.info.ModuleBuildPathInfo
import com.sickworm.intellij.jugg.project.info.ModuleInfo
import org.jetbrains.kotlin.cli.common.ExitCode
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mockito.Mockito.mockConstruction
import org.mockito.kotlin.*
import java.io.File
import java.io.PrintStream
import kotlin.test.*

/** L2 regressions for final diagnostics and artifacts across compiler recovery. */
class KotlinCompilerRetryTest {
    @get:Rule val folder = TemporaryFolder()
    private val logger = mock<Logger>()
    private val original = "java.io.FileNotFoundException: /baseline/Missing.class"

    @Test fun `failed recovery returns and reports the original error`() {
        val result = compile(ExitCode.INTERNAL_ERROR, ExitCode.COMPILATION_ERROR)
        assertFalse(result.isAllSuccess)
        assertEquals(original, result.failedFiles.single().getFailure().errorMessages)
        assertTrue(result.outputs.isEmpty())
        verify(logger).warn(original)
        verify(logger, never()).warn("error: unresolved reference: RetryOnly")
    }

    @Test fun `successful recovery returns artifacts without intermediate diagnostics`() {
        val result = compile(ExitCode.INTERNAL_ERROR, ExitCode.OK)
        assertTrue(result.isAllSuccess)
        assertTrue(result.outputs.single().file.isFile)
        verify(logger, never()).warn(original)
    }

    @Test fun `ordinary source failure still reports its diagnostic`() {
        val result = compile(ExitCode.COMPILATION_ERROR, null)
        assertFalse(result.isAllSuccess)
        verify(logger).warn("error: unresolved reference: RetryOnly")
    }

    @Test fun `first attempt success returns artifacts`() {
        val result = compile(ExitCode.OK, null)
        assertTrue(result.isAllSuccess)
        assertTrue(result.outputs.single().file.isFile)
    }

    @Test fun `sequential plugin disables accumulate across compiles`() {
        val root = folder.newFolder()
        val pluginA = File(root, "alpha-plugin.jar").apply { writeBytes(byteArrayOf(1)) }
        val pluginB = File(root, "beta-plugin.jar").apply { writeBytes(byteArrayOf(2)) }
        val (context, module, task, source) = createCompileFixture(root)
        val options = KotlinCompilerInvoker.Options(
            forceUseEmbeddedKotlinCompiler = true,
            javaSourceDirs = emptyList(),
            kotlinPlugins = listOf(pluginA, pluginB),
        )
        val recordedArgs = mutableListOf<List<String>>()
        val responses = ArrayDeque(listOf(
            ExitCode.COMPILATION_ERROR to "error: Plugin \"alpha\" usage",
            ExitCode.OK to null,
            ExitCode.COMPILATION_ERROR to "error: Plugin \"beta\" usage",
            ExitCode.OK to null,
            ExitCode.OK to null,
        ))

        mockConstruction(K2JVMCompilerIsolate::class.java) { compiler, _ ->
            whenever(compiler.exec(any(), any())).thenAnswer { invocation ->
                val stream = invocation.getArgument<PrintStream>(0)
                val args = invocation.getArgument<Array<String>>(1)
                recordedArgs.add(args.toList())
                val (code, message) = responses.removeFirst()
                if (code == ExitCode.OK) {
                    writeOutput(stream, args, source, code)
                } else {
                    stream.println(requireNotNull(message))
                }
                code
            }
        }.use {
            val invoker = KotlinCompilerInvoker()
            assertTrue(invoker.compile(context, module, task, logger, options).isAllSuccess)
            assertTrue(invoker.compile(context, module, task, logger, options).isAllSuccess)
            assertTrue(invoker.compile(context, module, task, logger, options).isAllSuccess)
        }

        assertEquals(5, recordedArgs.size)
        assertTrue("-Xplugin=${pluginA.path}" in recordedArgs[0])
        assertTrue("-Xplugin=${pluginB.path}" in recordedArgs[0])
        assertFalse("-Xplugin=${pluginA.path}" in recordedArgs[1])
        assertTrue("-Xplugin=${pluginB.path}" in recordedArgs[1])
        assertFalse("-Xplugin=${pluginA.path}" in recordedArgs[2])
        assertTrue("-Xplugin=${pluginB.path}" in recordedArgs[2])
        assertFalse("-Xplugin=${pluginA.path}" in recordedArgs[3])
        assertFalse("-Xplugin=${pluginB.path}" in recordedArgs[3])
        assertFalse("-Xplugin=${pluginA.path}" in recordedArgs[4])
        assertFalse("-Xplugin=${pluginB.path}" in recordedArgs[4])
    }

    @Test fun `failed retry does not leak temporary disabled plugins or jvm target to next compile`() {
        val root = folder.newFolder()
        val pluginA = File(root, "alpha-plugin.jar").apply { writeBytes(byteArrayOf(1)) }
        val (context, module, task, source) = createCompileFixture(root, kotlinJvmTarget = "1.8")
        val options = KotlinCompilerInvoker.Options(
            forceUseEmbeddedKotlinCompiler = true,
            javaSourceDirs = emptyList(),
            kotlinPlugins = listOf(pluginA),
        )
        val recordedArgs = mutableListOf<List<String>>()
        val responses = ArrayDeque(listOf(
            ExitCode.COMPILATION_ERROR to listOf(
                "error: Plugin \"alpha\" usage",
                "error: cannot inline bytecode built with JVM target 21 into bytecode that is being built with JVM target 1.8. Specify proper '-jvm-target' option.",
            ),
            ExitCode.COMPILATION_ERROR to listOf("error: unresolved reference: RetryStillFails"),
            ExitCode.OK to emptyList(),
        ))

        mockConstruction(K2JVMCompilerIsolate::class.java) { compiler, _ ->
            whenever(compiler.exec(any(), any())).thenAnswer { invocation ->
                val stream = invocation.getArgument<PrintStream>(0)
                val args = invocation.getArgument<Array<String>>(1)
                recordedArgs.add(args.toList())
                val (code, messages) = responses.removeFirst()
                if (code == ExitCode.OK) {
                    writeOutput(stream, args, source, code)
                } else {
                    messages.forEach(stream::println)
                }
                code
            }
        }.use {
            val invoker = KotlinCompilerInvoker()
            assertFalse(invoker.compile(context, module, task, logger, options).isAllSuccess)
            assertTrue(invoker.compile(context, module, task, logger, options).isAllSuccess)
        }

        assertEquals(3, recordedArgs.size)
        assertTrue("-Xplugin=${pluginA.path}" in recordedArgs[0])
        assertEquals("1.8", jvmTargetArg(recordedArgs[0]))
        assertFalse("-Xplugin=${pluginA.path}" in recordedArgs[1])
        assertEquals("21", jvmTargetArg(recordedArgs[1]))
        assertTrue("-Xplugin=${pluginA.path}" in recordedArgs[2])
        assertEquals("1.8", jvmTargetArg(recordedArgs[2]))
    }

    @Test fun `committed jvm target is preserved after later successes and failed retries`() {
        val root = folder.newFolder()
        val (context, module, task, source) = createCompileFixture(root, kotlinJvmTarget = "1.8")
        val options = KotlinCompilerInvoker.Options(
            forceUseEmbeddedKotlinCompiler = true,
            javaSourceDirs = emptyList(),
        )
        val recordedArgs = mutableListOf<List<String>>()
        val responses = ArrayDeque(listOf(
            ExitCode.COMPILATION_ERROR to "error: cannot inline bytecode built with JVM target 21 into bytecode that is being built with JVM target 1.8. Specify proper '-jvm-target' option.",
            ExitCode.OK to null,
            ExitCode.OK to null,
            ExitCode.COMPILATION_ERROR to "error: cannot inline bytecode built with JVM target 17 into bytecode that is being built with JVM target 21. Specify proper '-jvm-target' option.",
            ExitCode.COMPILATION_ERROR to "error: unresolved reference: StillBroken",
            ExitCode.OK to null,
        ))

        mockConstruction(K2JVMCompilerIsolate::class.java) { compiler, _ ->
            whenever(compiler.exec(any(), any())).thenAnswer { invocation ->
                val stream = invocation.getArgument<PrintStream>(0)
                val args = invocation.getArgument<Array<String>>(1)
                recordedArgs.add(args.toList())
                val (code, message) = responses.removeFirst()
                if (code == ExitCode.OK) {
                    writeOutput(stream, args, source, code)
                } else {
                    stream.println(requireNotNull(message))
                }
                code
            }
        }.use {
            val invoker = KotlinCompilerInvoker()
            // Compile 1: retries with 21 and commits properJvmTarget = "21".
            assertTrue(invoker.compile(context, module, task, logger, options).isAllSuccess)
            // Compile 2: succeeds without retry; must keep committed properJvmTarget = "21".
            assertTrue(invoker.compile(context, module, task, logger, options).isAllSuccess)
            // Compile 3: retries with 17 and fails; must not leak 17 or lose committed 21.
            assertFalse(invoker.compile(context, module, task, logger, options).isAllSuccess)
            // Compile 4: must still use committed properJvmTarget = "21".
            assertTrue(invoker.compile(context, module, task, logger, options).isAllSuccess)
        }

        assertEquals(6, recordedArgs.size)
        assertEquals("1.8", jvmTargetArg(recordedArgs[0]))
        assertEquals("21", jvmTargetArg(recordedArgs[1]))
        assertEquals("21", jvmTargetArg(recordedArgs[2]))
        assertEquals("21", jvmTargetArg(recordedArgs[3]))
        assertEquals("17", jvmTargetArg(recordedArgs[4]))
        assertEquals("21", jvmTargetArg(recordedArgs[5]))
    }

    @Test fun `unsupported project plugin option commits fingerprint only when retry succeeds`() {
        val root = folder.newFolder()
        val pluginJar = File(root, "custom-plugin.jar").apply { writeBytes(byteArrayOf(1)) }
        val (context, module, task, source) = createCompileFixture(root)
        val options = KotlinCompilerInvoker.Options(
            forceUseEmbeddedKotlinCompiler = true,
            javaSourceDirs = emptyList(),
            kotlinPlugins = listOf(pluginJar),
            kotlinPluginOptions = listOf("plugin:my.plugin:unsupportedOpt=true"),
        )
        val recordedArgs = mutableListOf<List<String>>()
        val responses = ArrayDeque(listOf(
            // Compile 1: fails with unsupported option -> retry without option also fails -> must NOT commit fingerprint.
            ExitCode.COMPILATION_ERROR to "error: unsupported plugin option: plugin:my.plugin:unsupportedOpt",
            ExitCode.COMPILATION_ERROR to "error: unresolved reference: StillBroken",
            // Compile 2: fails with unsupported option again (option must still be passed!) -> retry succeeds -> commits fingerprint.
            ExitCode.COMPILATION_ERROR to "error: unsupported plugin option: plugin:my.plugin:unsupportedOpt",
            ExitCode.OK to null,
            // Compile 3: committed fingerprint skips the option immediately without retry.
            ExitCode.OK to null,
        ))

        mockConstruction(K2JVMCompilerIsolate::class.java) { compiler, _ ->
            whenever(compiler.exec(any(), any())).thenAnswer { invocation ->
                val stream = invocation.getArgument<PrintStream>(0)
                val args = invocation.getArgument<Array<String>>(1)
                recordedArgs.add(args.toList())
                val (code, message) = responses.removeFirst()
                if (code == ExitCode.OK) {
                    writeOutput(stream, args, source, code)
                } else {
                    stream.println(requireNotNull(message))
                }
                code
            }
        }.use {
            val invoker = KotlinCompilerInvoker()
            assertFalse(invoker.compile(context, module, task, logger, options).isAllSuccess)
            assertTrue(invoker.compile(context, module, task, logger, options).isAllSuccess)
            assertTrue(invoker.compile(context, module, task, logger, options).isAllSuccess)
        }

        assertEquals(5, recordedArgs.size)
        assertTrue(recordedArgs[0].contains("plugin:my.plugin:unsupportedOpt=true"))
        assertFalse(recordedArgs[1].contains("plugin:my.plugin:unsupportedOpt=true"))
        assertTrue(recordedArgs[2].contains("plugin:my.plugin:unsupportedOpt=true"))
        assertFalse(recordedArgs[3].contains("plugin:my.plugin:unsupportedOpt=true"))
        assertFalse(recordedArgs[4].contains("plugin:my.plugin:unsupportedOpt=true"))
    }

    @Test fun `ide file system close conflict switches to isolated process and remembers toolchain`() {
        val root = folder.newFolder()
        val compilerJar = File(root, "kotlin-compiler-embeddable-1.9.23.jar").apply { writeBytes(byteArrayOf(1)) }
        val module = ModuleInfo.virtualModule.copy(
            name = "sample",
            moduleRootDir = root,
            projectRootDir = root,
            buildVariant = "debug",
            buildPathInfo = ModuleBuildPathInfo(root, root, "debug", buildDirRelativePath = ""),
            kotlinPlugins = listOf(compilerJar),
        )
        val source = File(root, "Source.kt").apply { writeText("class Source") }
        val context = mock<ICompileContext>()
        whenever(context.projectDir).thenReturn(root)
        whenever(context.tempCompileDir).thenReturn(File(root, "tmp").apply { mkdirs() })
        whenever(context.modules).thenReturn(mapOf(module.name to module))
        whenever(context.getModuleDependencies(any(), any())).thenReturn(emptyList())
        whenever(context.getParentModules(any(), any())).thenReturn(listOf(module))
        whenever(context.cmdCompileEnv).thenReturn(emptyList())
        val task = CompileTask(
            listOf(CompileFile(CompileFile.Type.Kotlin, source, root, module)),
            File(root, "output").apply { mkdirs() },
            CompileStatusHolder.DEFAULT,
        )
        val options = KotlinCompilerInvoker.Options(
            forceUseEmbeddedKotlinCompiler = false,
            javaSourceDirs = emptyList(),
        )

        var inProcessCalls = 0
        var isolatedCalls = 0
        mockConstruction(K2JVMCompilerIsolate::class.java) { compiler, _ ->
            whenever(compiler.isUseProjectCompiler).thenReturn(true)
            whenever(compiler.exec(any(), any())).thenAnswer { invocation ->
                inProcessCalls++
                val stream = invocation.getArgument<PrintStream>(0)
                stream.println("exception: java.lang.UnsupportedOperationException: close")
                stream.println("\tat com.intellij.platform.core.nio.fs.DelegatingFileSystem.close(DelegatingFileSystem.java:1)")
                stream.println("\tat org.jetbrains.kotlin.com.intellij.ide.plugins.DescriptorLoadingContext.close(DescriptorLoadingContext.kt:1)")
                ExitCode.INTERNAL_ERROR
            }
        }.use {
            mockConstruction(KotlinCompilerProcessRunner::class.java) { runner, _ ->
                whenever(runner.exec(any(), any(), any(), any(), any(), any(), anyOrNull())).thenAnswer { invocation ->
                    isolatedCalls++
                    val args = invocation.getArgument<List<String>>(4).toTypedArray()
                    val stream = invocation.getArgument<PrintStream>(5)
                    writeOutput(stream, args, source, ExitCode.OK)
                    ExitCode.OK
                }
            }.use {
                val invoker = KotlinCompilerInvoker()
                // First compile hits IDE FS conflict in-process -> retries in isolated process.
                assertTrue(invoker.compile(context, module, task, logger, options).isAllSuccess)
                // Second compile goes directly to isolated process without touching in-process compiler again.
                assertTrue(invoker.compile(context, module, task, logger, options).isAllSuccess)
            }
        }

        assertEquals(1, inProcessCalls)
        assertEquals(2, isolatedCalls)
    }

    private data class CompileFixture(
        val context: ICompileContext,
        val module: ModuleInfo,
        val task: CompileTask,
        val source: File,
    )

    private fun createCompileFixture(root: File, kotlinJvmTarget: String? = null): CompileFixture {
        val module = ModuleInfo.virtualModule.copy(
            name = "sample", moduleRootDir = root, projectRootDir = root, buildVariant = "debug",
            buildPathInfo = ModuleBuildPathInfo(root, root, "debug", buildDirRelativePath = ""),
            kotlinJvmTarget = kotlinJvmTarget,
        )
        val source = File(root, "Source.kt").apply { writeText("class Source") }
        val context = mock<ICompileContext>()
        whenever(context.projectDir).thenReturn(root)
        whenever(context.tempCompileDir).thenReturn(File(root, "tmp").apply { mkdirs() })
        whenever(context.modules).thenReturn(mapOf(module.name to module))
        whenever(context.getModuleDependencies(any(), any())).thenReturn(emptyList())
        val task = CompileTask(listOf(CompileFile(CompileFile.Type.Kotlin, source, root, module)),
            File(root, "output").apply { mkdirs() }, CompileStatusHolder.DEFAULT)
        return CompileFixture(context, module, task, source)
    }

    private fun jvmTargetArg(args: List<String>): String {
        val index = args.indexOf("-jvm-target")
        assertTrue(index >= 0 && index + 1 < args.size, "Missing -jvm-target in args: $args")
        return args[index + 1]
    }

    private fun compile(first: ExitCode, retry: ExitCode?): CompileResult {
        val root = folder.newFolder()
        val module = ModuleInfo.virtualModule.copy(
            name = "sample", moduleRootDir = root, projectRootDir = root, buildVariant = "debug",
            buildPathInfo = ModuleBuildPathInfo(root, root, "debug", buildDirRelativePath = ""),
        )
        val source = File(root, "Source.kt").apply { writeText("class Source") }
        val context = mock<ICompileContext>()
        whenever(context.projectDir).thenReturn(root)
        whenever(context.tempCompileDir).thenReturn(File(root, "tmp").apply { mkdirs() })
        whenever(context.modules).thenReturn(mapOf(module.name to module))
        whenever(context.getModuleDependencies(any(), any())).thenReturn(emptyList())
        val task = CompileTask(listOf(CompileFile(CompileFile.Type.Kotlin, source, root, module)),
            File(root, "output").apply { mkdirs() }, CompileStatusHolder.DEFAULT)
        var attempts = 0
        mockConstruction(K2JVMCompilerIsolate::class.java) { compiler, _ ->
            whenever(compiler.exec(any(), any())).thenAnswer { invocation ->
                val code = if (attempts++ == 0) first else requireNotNull(retry)
                writeOutput(invocation.getArgument(0), invocation.getArgument(1), source, code)
                code
            }
        }.use {
            val result = KotlinCompilerInvoker().compile(context, module, task, logger,
                KotlinCompilerInvoker.Options(forceUseEmbeddedKotlinCompiler = true, javaSourceDirs = emptyList()))
            assertEquals(if (retry == null) 1 else 2, attempts)
            return result
        }
    }

    private fun writeOutput(stream: PrintStream, args: Array<String>, source: File, code: ExitCode) {
        when (code) {
            ExitCode.INTERNAL_ERROR -> stream.println("exception: $original")
            ExitCode.OK -> {
                val output = File(args[args.indexOf("-d") + 1], "Source.class")
                output.parentFile.mkdirs()
                output.writeBytes(byteArrayOf(1))
                stream.println("output: output:\n${output.path}\nSources:\n${source.path}")
            }
            else -> stream.println("error: unresolved reference: RetryOnly")
        }
    }
}
