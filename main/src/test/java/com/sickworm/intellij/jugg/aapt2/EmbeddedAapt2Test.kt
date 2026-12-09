package com.sickworm.intellij.jugg.aapt2

import com.sickworm.intellij.jugg.compiler.isMac
import com.sickworm.intellij.jugg.compiler.isWindows
import com.sickworm.intellij.jugg.project.runtime.JuggGlobalPathManager
import org.junit.Test
import java.io.File
import java.net.URLClassLoader
import java.nio.file.Files
import java.nio.file.attribute.FileTime
import java.util.concurrent.TimeUnit
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue

class EmbeddedAapt2Test {
    @Test
    fun `extracts into versioned directory with stable process name and reuses existing file`() {
        val home = Files.createTempDirectory("jugg-aapt2-test").toFile()
        try {
            runIsolatedMain(home, "extract")
            runIsolatedMain(home, "reuse")
        } finally {
            home.deleteRecursively()
        }
    }

    private fun runIsolatedMain(home: File, mode: String) {
        val classpath = generateSequence(javaClass.classLoader) { it.parent }
            .filterIsInstance<URLClassLoader>()
            .flatMap { it.urLs.asSequence() }
            .map { File(it.toURI()).path }
            .plus(System.getProperty("java.class.path").split(File.pathSeparator))
            .distinct().joinToString(File.pathSeparator)
        val output = File(home, "output-$mode.log")
        val java = File(System.getProperty("java.home"), "bin/java").path
        val process = ProcessBuilder(java, "-Duser.home=${home.path}", "-cp", classpath,
            javaClass.name, mode).redirectErrorStream(true).redirectOutput(output).start()
        try {
            assertTrue(process.waitFor(30, TimeUnit.SECONDS), "Isolated aapt2 preparation ($mode) timed out")
            assertEquals(0, process.exitValue(), output.readText())
        } finally {
            if (process.isAlive) process.destroyForcibly().waitFor()
        }
    }

    companion object {
        private val REUSE_TIMESTAMP = FileTime.fromMillis(1234567890000)

        private fun currentPlatformResource(): String = when {
            isMac -> "/tools/darwin/aapt2-inclink"
            isWindows -> "/tools/windows/aapt2-inclink.exe"
            else -> "/tools/linux/aapt2-inclink"
        }

        @JvmStatic
        fun main(args: Array<String>) {
            val resource = currentPlatformResource()
            val mode = args.firstOrNull() ?: "extract"
            if (mode == "extract") {
                val otherVersionExecutable = JuggGlobalPathManager.resourceFile(
                    Aapt2DaemonInvoker.versionedTargetPath(resource, version = "2.19.15"),
                )
                otherVersionExecutable.parentFile.mkdirs()
                otherVersionExecutable.writeText("other version executable")

                val executable = Aapt2DaemonInvoker.getEmbeddedAapt2()
                assertEquals(resource.substringAfterLast('/'), executable.name)
                assertEquals(Aapt2DaemonInvoker.EMBEDDED_AAPT2_VERSION, executable.parentFile.name)
                assertTrue(executable.canExecute())
                val bundled = EmbeddedAapt2Test::class.java.getResourceAsStream(resource)!!.use { it.readBytes() }
                assertContentEquals(bundled, executable.readBytes())
                assertTrue(otherVersionExecutable.exists(), "Other version directories should not be deleted")

                Files.setLastModifiedTime(executable.toPath(), REUSE_TIMESTAMP)
                assertSame(executable, Aapt2DaemonInvoker.getEmbeddedAapt2())
                assertEquals(REUSE_TIMESTAMP, Files.getLastModifiedTime(executable.toPath()))
            } else {
                val executable = Aapt2DaemonInvoker.getEmbeddedAapt2()
                assertEquals(resource.substringAfterLast('/'), executable.name)
                assertEquals(Aapt2DaemonInvoker.EMBEDDED_AAPT2_VERSION, executable.parentFile.name)
                assertTrue(executable.canExecute())
                assertEquals(REUSE_TIMESTAMP, Files.getLastModifiedTime(executable.toPath()))
            }
        }
    }
}
