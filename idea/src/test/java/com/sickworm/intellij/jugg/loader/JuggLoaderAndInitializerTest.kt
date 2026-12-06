package com.sickworm.intellij.jugg.loader

import com.google.gson.Gson
import com.intellij.openapi.project.Project
import com.sickworm.intellij.jugg.ai.mcp.McpLocalServer
import com.sickworm.intellij.jugg.ide.IJuggManagerCaller
import com.sickworm.intellij.jugg.platform.PlatformApi
import com.sickworm.intellij.jugg.project.runtime.HotUpdateLoadManifest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mockito.Mockito
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import java.io.File
import kotlin.test.assertFailsWith

class JuggLoaderAndInitializerTest {

    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun `shouldUseOriginClassLoader isolates host packages and bridge types while allowing JuggManagerCreator and hot-updatable classes`() {
        assertFalse(JuggLoader.shouldUseOriginClassLoader(JuggManagerCreator::class.java.name))
        assertTrue(JuggLoader.shouldUseOriginClassLoader("com.sickworm.intellij.jugg.loader.JuggLoader"))
        assertTrue(JuggLoader.shouldUseOriginClassLoader("com.sickworm.intellij.jugg.ide.IJuggManagerCaller"))
        assertTrue(JuggLoader.shouldUseOriginClassLoader("${PlatformApi::class.java.name}\$Companion"))
        assertTrue(JuggLoader.shouldUseOriginClassLoader("kotlin.jvm.functions.Function1"))

        assertFalse(JuggLoader.shouldUseOriginClassLoader("com.sickworm.intellij.jugg.compiler.JuggCompiler"))
        assertFalse(JuggLoader.shouldUseOriginClassLoader("DefaultPackageClass"))
    }

    @Test
    fun `resolveActiveClassLoader returns origin for empty list, caches by key, invalidates on key change, and rejects missing jar`() {
        val project = mock<Project>()
        val storageDir = folder.newFolder("jars")
        val jarA = File(storageDir, "jugg-a.jar").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val jarB = File(storageDir, "jugg-b.jar").apply { writeBytes(byteArrayOf(4, 5, 6)) }
        val loader = JuggLoader(project, folder.root)

        val origin = loader.resolveActiveClassLoader(emptyArray(), storageDir)
        assertSame(JuggLoader::class.java.classLoader, origin)
        assertSame(origin, JuggLoader.getClassLoader())

        val hot1 = loader.resolveActiveClassLoader(arrayOf(jarA.name), storageDir)
        assertTrue(hot1 is JuggPriorityURLClassLoader)
        val hot1Cached = loader.resolveActiveClassLoader(arrayOf(jarA.name), storageDir)
        assertSame("Identical cacheKey should reuse cached hot-update classloader", hot1, hot1Cached)

        val hot2 = loader.resolveActiveClassLoader(arrayOf(jarB.name), storageDir)
        assertNotSame("Changed jar list must invalidate cached classloader", hot1, hot2)

        assertFailsWith<IllegalStateException> {
            loader.resolveActiveClassLoader(arrayOf("missing.jar"), storageDir)
        }

        // Restore origin classloader so static state does not leak to other tests.
        loader.resolveActiveClassLoader(emptyArray(), storageDir)
    }

    @Test
    fun `JuggHotUpdateBootstrap validates embedded build time and corrupt manifest safely`() {
        val manifestFile = File(folder.root, "load_manifest.json")
        assertArrayEquals(emptyArray(), JuggHotUpdateBootstrap.resolveActiveJarFileNames(manifestFile, "ts-1"))

        manifestFile.writeText("{invalid-json")
        assertArrayEquals(emptyArray(), JuggHotUpdateBootstrap.resolveActiveJarFileNames(manifestFile, "ts-1"))

        val validManifest = HotUpdateLoadManifest(
            baseEmbeddedBuildTime = "ts-1",
            jarFileNames = listOf("a.jar", "b.jar"),
        )
        manifestFile.writeText(Gson().toJson(validManifest))
        assertArrayEquals(emptyArray(), JuggHotUpdateBootstrap.resolveActiveJarFileNames(manifestFile, ""))
        assertArrayEquals(emptyArray(), JuggHotUpdateBootstrap.resolveActiveJarFileNames(manifestFile, "ts-other"))
        assertArrayEquals(arrayOf("a.jar", "b.jar"), JuggHotUpdateBootstrap.resolveActiveJarFileNames(manifestFile, "ts-1"))
    }

    @Test
    fun `JuggInitializer manages multi-project lifecycle, normalizes projectDir lookup, and stops MCP server only on last close`() {
        val dirA = folder.newFolder("proj-a")
        val dirB = folder.newFolder("proj-b")
        val projectA = mock<Project>().apply { whenever(basePath).thenReturn(dirA.absolutePath) }
        val projectB = mock<Project>().apply { whenever(basePath).thenReturn(dirB.absolutePath) }
        val callerA = mock<IJuggManagerCaller>()
        val callerB = mock<IJuggManagerCaller>()

        var initCount = 0
        val serverField = McpLocalServer::class.java.getDeclaredField("server").apply { isAccessible = true }
        Mockito.mockConstruction(JuggLoader::class.java) { loader, context ->
            val projDir = context.arguments()[1] as File
            whenever(loader.juggManager).thenReturn(if (projDir == dirA) callerA else callerB)
            whenever(loader.init()).thenAnswer { initCount++; Unit }
        }.use {
            try {
                JuggInitializer.init(projectA)
                JuggInitializer.init(projectA) // idempotent duplicate init
                JuggInitializer.init(projectB)

                assertEquals(2, initCount)
                assertTrue(serverField.get(McpLocalServer) != null)
                assertSame(callerA, JuggInitializer.getManager(projectA))
                assertSame(callerA, JuggInitializer.getManager(dirA.absolutePath + "/"))
                assertSame(callerB, JuggInitializer.getManager("  ${dirB.absolutePath}/  "))
                assertNull(JuggInitializer.getManager(null as Project?))

                // Closing first project must NOT stop McpLocalServer while second project remains open.
                JuggInitializer.release(projectA)
                assertTrue(serverField.get(McpLocalServer) != null)
                assertNull(JuggInitializer.getManager(projectA))
                assertSame(callerB, JuggInitializer.getManager(projectB))

                // Closing last project stops McpLocalServer.
                JuggInitializer.release(projectB)
                assertNull(serverField.get(McpLocalServer))
                assertTrue(JuggInitializer.getInitializedProjectDirs().isEmpty())
            } finally {
                JuggInitializer.release(projectA)
                JuggInitializer.release(projectB)
                McpLocalServer.stop()
            }
        }
    }
}
