package com.sickworm.intellij.jugg.runtime

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.File
import java.net.URLClassLoader
import java.nio.file.Files
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream

class PluginInfoReaderTest {

    @Test
    fun `reads version and compile timestamp from given classloader manifest`() {
        val tempDir = Files.createTempDirectory("plugin-info-reader-test").toFile()
        val jarFile = createJar(
            tempDir.resolve("hot-update.jar"),
            "Version: 4.0.99\nCompile-Timestamp: 20261205999999\n",
        )
        try {
            URLClassLoader(arrayOf(jarFile.toURI().toURL()), null).use { classLoader ->
                val manifest = PluginInfoReader.readManifest(classLoader)
                assertNotNull(manifest)
                assertEquals("4.0.99", PluginInfoReader.getPluginVersion(classLoader))
                assertEquals("20261205999999", PluginInfoReader.getPluginCompileTimestamp(classLoader))
                assertEquals("4.0.99", PluginInfoReader.getPluginVersion(manifest))
                assertEquals("20261205999999", PluginInfoReader.getPluginCompileTimestamp(manifest))
            }
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `returns defaults when given classloader has no plugin info manifest`() {
        val tempDir = Files.createTempDirectory("plugin-info-reader-empty").toFile()
        val jarFile = createJar(tempDir.resolve("empty.jar"), manifestContent = null)
        try {
            URLClassLoader(arrayOf(jarFile.toURI().toURL()), null).use { classLoader ->
                assertNull(PluginInfoReader.readManifest(classLoader))
                assertEquals("unknown", PluginInfoReader.getPluginVersion(classLoader))
                assertEquals("", PluginInfoReader.getPluginCompileTimestamp(classLoader))
            }
        } finally {
            tempDir.deleteRecursively()
        }
    }

    private fun createJar(targetJar: File, manifestContent: String?): File {
        JarOutputStream(targetJar.outputStream()).use { jar ->
            if (manifestContent != null) {
                jar.putNextEntry(JarEntry("META-INF/JUGG_PLUGIN_INFO.MF"))
                jar.write(manifestContent.toByteArray())
                jar.closeEntry()
            } else {
                jar.putNextEntry(JarEntry("placeholder.txt"))
                jar.write("empty".toByteArray())
                jar.closeEntry()
            }
        }
        return targetJar
    }
}
