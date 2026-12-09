package com.sickworm.intellij.jugg.compile

import com.intellij.openapi.util.Disposer
import com.sickworm.intellij.jugg.compiler.CompileFile
import com.sickworm.intellij.jugg.compiler.CompileStatusHolder
import com.sickworm.intellij.jugg.compiler.CompileTask
import com.sickworm.intellij.jugg.compiler.clearDir
import com.sickworm.intellij.jugg.compiler.overlay.RJavaFixer
import com.sickworm.intellij.jugg.compiler.source.JavaCompiler
import com.sickworm.intellij.jugg.mock.*
import junit.framework.TestCase.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import kotlin.test.assertFalse

class RFileFixerTest {

    @Test
    fun testBigRJava() {
        val rFile = File(assetsDir, "java/com/example/myapplication/R.java")
        assertTrue(rFile.exists())

        // Isolate tempModule and outputs so compiled fake R*.class files never pollute android_demo_project/build/.
        val tempDir = Files.createTempDirectory("jugg-r-fixer-test").toFile()
        var javaCompiler: JavaCompiler? = null
        try {
            val compileContext = context.copy(
                tempCompileDir = File(tempDir, "compiled"),
                tempModuleDir = File(tempDir, "temp_module"),
                incrementalDataDir = File(tempDir, "incremental"),
            )
            val compiler = JavaCompiler(compileContext, mockParentDisposable)
            javaCompiler = compiler
            val baseDir = File(tempDir, "java")
            val outputDir = File(tempDir, "output")
            val tmpRFile = File(baseDir, "com/example/myapplication/R.java")
            rFile.copyTo(tmpRFile, overwrite = true)

            val task = CompileTask(
                listOf(CompileFile(CompileFile.Type.Java, tmpRFile, baseDir, compileContext.tempModule)),
                outputDir,
                CompileStatusHolder.DEFAULT,
            )
            var result = compiler.compile(task)
            assertFalse(result.isAllSuccess)

            RJavaFixer(logger).fixIfNeeded(tmpRFile)
            assertTrue(tmpRFile.readText().contains("public static class id1"))
            assertTrue(tmpRFile.readText().contains("public static final class id extends id1 {"))

            outputDir.clearDir()
            result = compiler.compile(task)
            assertTrue(result.isAllSuccess)
            assertTrue(result.outputs.isNotEmpty())
        } finally {
            javaCompiler?.let(Disposer::dispose)
            tempDir.deleteRecursively()
        }
    }

}