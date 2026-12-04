package com.sickworm.intellij.jugg.deploy.run

import com.android.tools.deployer.Version
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class StandaloneDeployerResourceTest {

    private val originalRootDir = System.getProperty("jugg.root.dir")

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @After
    fun tearDown() {
        if (originalRootDir == null) {
            System.clearProperty("jugg.root.dir")
        } else {
            System.setProperty("jugg.root.dir", originalRootDir)
        }
    }

    @Test
    fun `prepare validates protocol and extracts all installer binaries`() {
        // The runtime may have already selected the Gradle test root in this worker.
        val root = originalRootDir?.let(::File) ?: temporaryFolder.newFolder("jugg-home")
        System.setProperty("jugg.root.dir", root.absolutePath)

        val prepared = StandaloneDeployerResources.prepare()

        assertEquals(root.resolve("resources/deployer/quail").canonicalFile, prepared.directory)
        assertEquals(1, prepared.metadata.schemaVersion)
        assertEquals("c52d6b25", Version.hash())
        assertEquals(Version.hash(), prepared.metadata.protocolVersion)
        listOf("arm64-v8a", "armeabi-v7a", "x86", "x86_64").forEach { abi ->
            assertTrue(prepared.directory.resolve("installer/$abi/installer").isFile)
        }
        assertTrue(prepared.directory.resolve("LICENSE-APACHE-2.0.txt").isFile)
        assertTrue(prepared.directory.resolve("SOURCE_CLASSES.sha256").readLines().size > 40)
    }
}
