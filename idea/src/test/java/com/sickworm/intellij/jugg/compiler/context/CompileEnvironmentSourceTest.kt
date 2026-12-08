package com.sickworm.intellij.jugg.compiler.context

import com.intellij.openapi.project.Project
import com.intellij.openapi.projectRoots.ProjectJdkTable
import com.intellij.openapi.projectRoots.Sdk
import com.sickworm.intellij.jugg.mock.MockIoVirtualFile
import com.sickworm.intellij.jugg.mock.TestGlobal
import com.sickworm.intellij.jugg.platform.IPlatformApi
import com.sickworm.intellij.jugg.platform.PlatformApi
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mockito.Mockito
import org.mockito.kotlin.mock
import org.mockito.kotlin.whenever
import java.io.File

class CompileEnvironmentSourceTest {

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun ideaSource_readsCompileEnvironmentOnEveryCall() {
        TestGlobal.init()
        val originalPlatformApi = PlatformApi.impl
        val project = mock<Project>()
        val platformApi = mock<IPlatformApi>()
        whenever(platformApi.getGradleJdkPath(project, TestGlobal.logger)).thenReturn("/jdk/first", "/jdk/second")
        whenever(platformApi.getAndroidHomePath(TestGlobal.logger)).thenReturn("/android/sdk")
        PlatformApi.impl = platformApi
        try {
            val source = IdeaCompileEnvironmentSource(project)

            val first = source.buildCompileEnv(TestGlobal.logger)
            val second = source.buildCompileEnv(TestGlobal.logger)

            assertTrue(first.contains("JAVA_HOME=/jdk/first"))
            assertTrue(second.contains("JAVA_HOME=/jdk/second"))
        } finally {
            PlatformApi.impl = originalPlatformApi
        }
    }

    @Test
    fun ideaSource_prefersIdeAndroidSdkOverLocalPropertiesAndEnvironment() {
        TestGlobal.init()
        val projectDir = temporaryFolder.newFolder("project")
        val ideSdkDir = createAndroidSdkDir(temporaryFolder.newFolder("ide-sdk"))
        val localSdkDir = temporaryFolder.newFolder("local-sdk")
        val envSdkDir = temporaryFolder.newFolder("env-sdk")
        projectDir.resolve("local.properties").writeText("sdk.dir=${localSdkDir.invariantSeparatorsPath}\n")

        val project = mock<Project>()
        whenever(project.basePath).thenReturn(projectDir.absolutePath)

        val ideSdk = mock<Sdk>()
        whenever(ideSdk.name).thenReturn("Android API 34")
        whenever(ideSdk.homePath).thenReturn(ideSdkDir.absolutePath)
        whenever(ideSdk.homeDirectory).thenReturn(MockIoVirtualFile(ideSdkDir))

        withAndroidSdkEnvironment(
            jdks = arrayOf(ideSdk),
            environment = mapOf("ANDROID_HOME" to envSdkDir.absolutePath),
        ) {
            val actual = IdeaCompileEnvironmentSource(project).getAndroidHome(TestGlobal.logger)
            assertEquals(ideSdkDir, actual)
        }
    }

    @Test
    fun ideaSource_fallsBackToLocalPropertiesBeforeEnvironmentWhenIdeSdkMissing() {
        TestGlobal.init()
        val projectDir = temporaryFolder.newFolder("project")
        val localSdkDir = temporaryFolder.newFolder("local-sdk")
        val envSdkDir = temporaryFolder.newFolder("env-sdk")
        projectDir.resolve("local.properties").writeText("sdk.dir=${localSdkDir.invariantSeparatorsPath}\n")

        val project = mock<Project>()
        whenever(project.basePath).thenReturn(projectDir.absolutePath)

        withAndroidSdkEnvironment(
            jdks = emptyArray(),
            environment = mapOf("ANDROID_HOME" to envSdkDir.absolutePath),
        ) {
            val actual = IdeaCompileEnvironmentSource(project).getAndroidHome(TestGlobal.logger)
            assertEquals(localSdkDir.canonicalFile, actual)
        }
    }

    @Test
    fun ideaSource_ignoresInvalidPathsAndFallsBackToAndroidHomeThenAndroidSdkRoot() {
        TestGlobal.init()
        val projectDir = temporaryFolder.newFolder("project")
        val invalidFile = temporaryFolder.newFile("not-a-dir")
        val missingDir = File(temporaryFolder.root, "missing-sdk")
        val homeSdkDir = temporaryFolder.newFolder("home-sdk")
        val rootSdkDir = temporaryFolder.newFolder("root-sdk")
        projectDir.resolve("local.properties").writeText("sdk.dir=${missingDir.invariantSeparatorsPath}\n")

        val project = mock<Project>()
        whenever(project.basePath).thenReturn(projectDir.absolutePath)

        withAndroidSdkEnvironment(
            jdks = emptyArray(),
            environment = mapOf(
                "ANDROID_HOME" to homeSdkDir.absolutePath,
                "ANDROID_SDK_ROOT" to rootSdkDir.absolutePath,
            ),
        ) {
            val actual = IdeaCompileEnvironmentSource(project).getAndroidHome(TestGlobal.logger)
            assertEquals(homeSdkDir.canonicalFile, actual)
        }

        withAndroidSdkEnvironment(
            jdks = emptyArray(),
            environment = mapOf(
                "ANDROID_HOME" to invalidFile.absolutePath,
                "ANDROID_SDK_ROOT" to rootSdkDir.absolutePath,
            ),
        ) {
            val actual = IdeaCompileEnvironmentSource(project).getAndroidHome(TestGlobal.logger)
            assertEquals(rootSdkDir.canonicalFile, actual)
        }
    }

    @Test
    fun ideaSource_returnsNullWhenAllAndroidSdkSourcesMissingOrInvalid() {
        TestGlobal.init()
        val projectDir = temporaryFolder.newFolder("project")
        val missingDir = File(temporaryFolder.root, "missing-sdk")
        projectDir.resolve("local.properties").writeText("sdk.dir=${missingDir.invariantSeparatorsPath}\n")

        val project = mock<Project>()
        whenever(project.basePath).thenReturn(projectDir.absolutePath)

        withAndroidSdkEnvironment(
            jdks = emptyArray(),
            environment = mapOf(
                "ANDROID_HOME" to "   ",
                "ANDROID_SDK_ROOT" to missingDir.absolutePath,
            ),
        ) {
            val actual = IdeaCompileEnvironmentSource(project).getAndroidHome(TestGlobal.logger)
            assertNull(actual)
        }
    }

    @Test
    fun ideaSource_skipsLocalPropertiesAndFallsBackToEnvWhenProjectBasePathMissingOrBlank() {
        TestGlobal.init()
        val envSdkDir = temporaryFolder.newFolder("env-sdk")

        listOf(null, "   ").forEach { basePath ->
            val project = mock<Project>()
            whenever(project.basePath).thenReturn(basePath)
            withAndroidSdkEnvironment(
                jdks = emptyArray(),
                environment = mapOf("ANDROID_HOME" to envSdkDir.absolutePath),
            ) {
                val actual = IdeaCompileEnvironmentSource(project).getAndroidHome(TestGlobal.logger)
                assertEquals(envSdkDir.canonicalFile, actual)
            }
        }
    }

    @Test
    fun ideaSource_resolvesRelativeSdkDirFromLocalPropertiesAgainstProjectDir() {
        TestGlobal.init()
        val projectDir = temporaryFolder.newFolder("project")
        val relativeSdkDir = temporaryFolder.newFolder("relative-sdk")
        projectDir.resolve("local.properties").writeText("sdk.dir=../relative-sdk\n")

        val project = mock<Project>()
        whenever(project.basePath).thenReturn(projectDir.absolutePath)

        withAndroidSdkEnvironment(jdks = emptyArray(), environment = emptyMap()) {
            val actual = IdeaCompileEnvironmentSource(project).getAndroidHome(TestGlobal.logger)
            assertEquals(relativeSdkDir.canonicalFile, actual)
        }
    }

    @Test
    fun ideaSource_resolvesEscapedAndUtf8SdkDirFromLocalProperties() {
        TestGlobal.init()
        val projectDir = temporaryFolder.newFolder("project")
        val isWindows = System.getProperty("os.name").lowercase().contains("win")
        val utf8SdkDir = temporaryFolder.newFolder(if (isWindows) "安卓 SDK 目录" else "安卓 SDK:目录")
        val escapedPath = utf8SdkDir.absolutePath
            .replace("\\", "\\\\")
            .replace(":", "\\:")
            .replace(" ", "\\ ")
        projectDir.resolve("local.properties").writeText("sdk.dir=$escapedPath\n", Charsets.UTF_8)

        val project = mock<Project>()
        whenever(project.basePath).thenReturn(projectDir.absolutePath)

        withAndroidSdkEnvironment(jdks = emptyArray(), environment = emptyMap()) {
            val actual = IdeaCompileEnvironmentSource(project).getAndroidHome(TestGlobal.logger)
            assertEquals(utf8SdkDir.canonicalFile, actual)
        }
    }

    @Test
    fun ideaSource_fallsBackToEnvWhenLocalPropertiesIsMalformed() {
        TestGlobal.init()
        val projectDir = temporaryFolder.newFolder("project")
        val envSdkDir = temporaryFolder.newFolder("env-sdk")
        // Malformed Unicode escape causes Properties.load to throw IllegalArgumentException.
        projectDir.resolve("local.properties").writeText("sdk.dir=\\uZZZZ\n", Charsets.UTF_8)

        val project = mock<Project>()
        whenever(project.basePath).thenReturn(projectDir.absolutePath)

        withAndroidSdkEnvironment(
            jdks = emptyArray(),
            environment = mapOf("ANDROID_HOME" to envSdkDir.absolutePath),
        ) {
            val actual = IdeaCompileEnvironmentSource(project).getAndroidHome(TestGlobal.logger)
            assertEquals(envSdkDir.canonicalFile, actual)
        }
    }

    private fun createAndroidSdkDir(sdkDir: File): File {
        File(sdkDir, "platforms/android-34").mkdirs()
        File(sdkDir, "build-tools/34.0.0").mkdirs()
        return sdkDir
    }

    private fun withAndroidSdkEnvironment(
        jdks: Array<Sdk>,
        environment: Map<String, String>,
        block: () -> Unit,
    ) {
        val originalPlatformApi = PlatformApi.impl
        val platformApi = mock<IPlatformApi>()
        whenever(platformApi.getEnvironmentVariables(TestGlobal.logger)).thenReturn(environment)
        val jdkTable = mock<ProjectJdkTable>()
        whenever(jdkTable.allJdks).thenReturn(jdks)
        PlatformApi.impl = platformApi
        try {
            Mockito.mockStatic(ProjectJdkTable::class.java).use { mockedTable ->
                mockedTable.`when`<ProjectJdkTable> { ProjectJdkTable.getInstance() }.thenReturn(jdkTable)
                block()
            }
        } finally {
            PlatformApi.impl = originalPlatformApi
        }
    }
}
