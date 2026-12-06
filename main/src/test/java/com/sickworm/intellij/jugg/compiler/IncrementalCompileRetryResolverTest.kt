package com.sickworm.intellij.jugg.compiler

import com.intellij.openapi.diagnostic.Logger
import com.sickworm.intellij.jugg.compiler.context.CompileContextManager
import com.sickworm.intellij.jugg.deploy.DeployFileManager
import com.sickworm.intellij.jugg.project.change.ChangedFile
import com.sickworm.intellij.jugg.project.change.GitFileChangesDetector
import com.sickworm.intellij.jugg.project.dependency.GradleProjectInfoLocalFetchManager
import com.sickworm.intellij.jugg.project.info.ModuleInfo
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.times
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import java.io.File
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** L1 regressions for incremental compile retry resolvers and chain short-circuiting. */
class IncrementalCompileRetryResolverTest {

    private val logger = mock<Logger>()

    @Test
    fun `GitChangesRetryResolver skips successful results and non-symbol errors`() {
        val gitDetector = mock<GitFileChangesDetector>()
        val deployFileManager = mock<DeployFileManager>()
        val resolver = GitChangesRetryResolver(gitDetector, deployFileManager, logger)

        assertFalse(resolver.resolve(successCompileResult()))
        assertFalse(resolver.resolve(failedCompileResult("Syntax error: expecting '}'")))

        verify(gitDetector, never()).updateChangedFiles()
    }

    @Test
    fun `GitChangesRetryResolver refreshes git on symbol errors and returns true only when undeployed count grows`() {
        val gitDetector = mock<GitFileChangesDetector>()
        val deployFileManager = mock<DeployFileManager>()
        val file1 = dummyChangedFile("A.kt")
        val file2 = dummyChangedFile("B.kt")
        whenever(deployFileManager.getUndeployedFiles()).thenReturn(
            listOf(file1),
            listOf(file1, file2),
            listOf(file1, file2),
            listOf(file1, file2),
        )
        val resolver = GitChangesRetryResolver(gitDetector, deployFileManager, logger)

        assertTrue(resolver.resolve(failedCompileResult("e: Foo.kt:3:1 unresolved reference: Bar")))
        assertFalse(resolver.resolve(failedCompileResult("compiler.err.cant.resolve.location: symbol class Baz")))

        verify(gitDetector, times(2)).updateChangedFiles()
    }

    @Test
    fun `IncrementalCompileRetryResolver skips non-dependency errors and short-circuits triggerMerge when update succeeds`() {
        val contextManager = mock<CompileContextManager>()
        val fetchManager = mock<GradleProjectInfoLocalFetchManager>()
        whenever(contextManager.updateCompileContext(eq(false), any(), any())).thenReturn(true)
        val resolver = IncrementalCompileRetryResolver(contextManager, fetchManager, logger)

        assertFalse(resolver.resolve(successCompileResult()))
        assertFalse(resolver.resolve(failedCompileResult("Type mismatch: inferred type is Int but String was expected")))
        verify(contextManager, never()).updateCompileContext(any(), any(), any())

        assertTrue(resolver.resolve(failedCompileResult("错误: 找不到符号 Foo")))
        verify(contextManager, times(1)).updateCompileContext(eq(false), eq(false), any())
        verify(contextManager, never()).triggerMerge()

        // Second invocation within the 2-hour cooldown must be throttled.
        assertFalse(resolver.resolve(failedCompileResult("cannot find symbol Bar")))
        verify(contextManager, times(1)).updateCompileContext(any(), any(), any())
    }

    @Test
    fun `IncrementalCompileRetryResolver falls back to triggerMerge when updateCompileContext returns false`() {
        val contextManager = mock<CompileContextManager>()
        val fetchManager = mock<GradleProjectInfoLocalFetchManager>()
        whenever(contextManager.updateCompileContext(eq(false), any(), any())).thenReturn(false)
        whenever(contextManager.triggerMerge()).thenReturn(true)
        val resolver = IncrementalCompileRetryResolver(contextManager, fetchManager, logger)

        assertTrue(resolver.resolve(failedCompileResult("程序包 com.example 不存在")))

        verify(contextManager, times(1)).updateCompileContext(eq(false), any(), any())
        verify(contextManager, times(1)).triggerMerge()
    }

    @Test
    fun `IncrementalCompileRetryResolverChain stops at first resolver that succeeds`() {
        val first = mock<IIncrementalCompileRetryResolver>()
        val second = mock<IIncrementalCompileRetryResolver>()
        val result = failedCompileResult("unresolved reference: Missing")
        val chain = IncrementalCompileRetryResolverChain(listOf(first, second))

        whenever(first.resolve(result)).thenReturn(true)
        assertTrue(chain.resolve(result))
        verify(first, times(1)).resolve(result)
        verify(second, never()).resolve(result)

        whenever(first.resolve(result)).thenReturn(false)
        whenever(second.resolve(result)).thenReturn(true)
        assertTrue(chain.resolve(result))
        verify(second, times(1)).resolve(result)
    }

    private fun dummyCompileFile(name: String): CompileFile {
        val root = File("/tmp/retry-resolver-test")
        return CompileFile(CompileFile.Type.Kotlin, File(root, name), root, ModuleInfo.virtualModule)
    }

    private fun dummyChangedFile(name: String): ChangedFile {
        val root = File("/tmp/retry-resolver-test")
        return ChangedFile(CompileFile.Type.Kotlin, File(root, name), root, ModuleInfo.virtualModule)
    }

    private fun successCompileResult(): CompileResult {
        val file = dummyCompileFile("Ok.kt")
        val task = CompileTask(listOf(file), File("/tmp/out"), CompileStatusHolder.DEFAULT)
        return CompileResult(task, listOf(Result.success(file)), emptyList())
    }

    private fun failedCompileResult(message: String): CompileResult {
        val file = dummyCompileFile("Fail.kt")
        val task = CompileTask(listOf(file), File("/tmp/out"), CompileStatusHolder.DEFAULT)
        return CompileResult(task, listOf(Result.failure(CompileError(file, listOf(1L to message)))), emptyList())
    }
}
