package com.sickworm.intellij.jugg.gradle.compile

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ConfigurationCacheCompatHelperTest {

    @get:Rule
    val folder = TemporaryFolder()

    private lateinit var originalUserHome: String
    private lateinit var fakeUserHome: File
    // Non-empty env without GRADLE_USER_HOME isolates tests from any host GRADLE_USER_HOME variable.
    private val cleanEnvWithoutGradleUserHome = listOf("JUGG_TEST_ENV=1")

    @Before
    fun setUp() {
        originalUserHome = System.getProperty("user.home")
        fakeUserHome = folder.newFolder("user-home")
        System.setProperty("user.home", fakeUserHome.absolutePath)
    }

    @After
    fun tearDown() {
        System.setProperty("user.home", originalUserHome)
    }

    @Test
    fun `missing gradle properties or disabled configuration cache returns empty args`() {
        val emptyDir = folder.newFolder("no-props")
        assertEquals(
            "",
            ConfigurationCacheCompatHelper.getDisableArgsIfEnabled(
                emptyDir,
                "./gradlew assembleDebug",
                compileEnv = cleanEnvWithoutGradleUserHome,
            ),
        )

        File(emptyDir, "gradle.properties").writeText("org.gradle.configuration-cache=false\n")
        assertEquals(
            "",
            ConfigurationCacheCompatHelper.getDisableArgsIfEnabled(
                emptyDir,
                "./gradlew assembleDebug",
                compileEnv = cleanEnvWithoutGradleUserHome,
            ),
        )
    }

    @Test
    fun `new and legacy configuration cache properties emit matching disable flags`() {
        val newPropDir = folder.newFolder("new-prop")
        File(newPropDir, "gradle.properties").writeText("org.gradle.configuration-cache=true\n")
        assertEquals(
            " -Dorg.gradle.configuration-cache=false",
            ConfigurationCacheCompatHelper.getDisableArgsIfEnabled(
                newPropDir,
                "./gradlew assembleDebug",
                compileEnv = cleanEnvWithoutGradleUserHome,
            ),
        )

        val oldPropDir = folder.newFolder("old-prop")
        File(oldPropDir, "gradle.properties").writeText("org.gradle.unsafe.configuration-cache=true\n")
        assertEquals(
            " -Dorg.gradle.unsafe.configuration-cache=false",
            ConfigurationCacheCompatHelper.getDisableArgsIfEnabled(
                oldPropDir,
                "./gradlew assembleDebug",
                compileEnv = cleanEnvWithoutGradleUserHome,
            ),
        )
    }

    @Test
    fun `reads default user home gradle properties when project properties omit configuration cache`() {
        val projectDir = folder.newFolder("project-without-cc")
        File(projectDir, "gradle.properties").writeText("org.gradle.jvmargs=-Xmx2048m\n")
        val userGradleDir = File(fakeUserHome, ".gradle").apply { mkdirs() }
        File(userGradleDir, "gradle.properties").writeText("org.gradle.configuration-cache=true\n")

        assertEquals(
            " -Dorg.gradle.configuration-cache=false",
            ConfigurationCacheCompatHelper.getDisableArgsIfEnabled(
                projectDir,
                "./gradlew assembleDebug",
                compileEnv = cleanEnvWithoutGradleUserHome,
            ),
        )
    }

    @Test
    fun `reads default user home gradle properties even when project has no gradle properties file`() {
        val projectDir = folder.newFolder("project-no-file")
        val userGradleDir = File(fakeUserHome, ".gradle").apply { mkdirs() }
        File(userGradleDir, "gradle.properties").writeText("org.gradle.configuration-cache=true\n")

        assertEquals(
            " -Dorg.gradle.configuration-cache=false",
            ConfigurationCacheCompatHelper.getDisableArgsIfEnabled(
                projectDir,
                "./gradlew assembleDebug",
                compileEnv = cleanEnvWithoutGradleUserHome,
            ),
        )
    }

    @Test
    fun `user gradle properties override project gradle properties in both directions`() {
        val userGradleDir = File(fakeUserHome, ".gradle").apply { mkdirs() }
        val userProps = File(userGradleDir, "gradle.properties")

        val projectFalseDir = folder.newFolder("project-false")
        File(projectFalseDir, "gradle.properties").writeText("org.gradle.configuration-cache=false\n")
        userProps.writeText("org.gradle.configuration-cache=true\n")
        assertEquals(
            " -Dorg.gradle.configuration-cache=false",
            ConfigurationCacheCompatHelper.getDisableArgsIfEnabled(
                projectFalseDir,
                "./gradlew assembleDebug",
                compileEnv = cleanEnvWithoutGradleUserHome,
            ),
        )

        val projectTrueDir = folder.newFolder("project-true")
        File(projectTrueDir, "gradle.properties").writeText("org.gradle.configuration-cache=true\n")
        userProps.writeText("org.gradle.configuration-cache=false\n")
        assertEquals(
            "",
            ConfigurationCacheCompatHelper.getDisableArgsIfEnabled(
                projectTrueDir,
                "./gradlew assembleDebug",
                compileEnv = cleanEnvWithoutGradleUserHome,
            ),
        )
    }

    @Test
    fun `resolves GRADLE_USER_HOME from compileEnv and CLI flags with CLI taking precedence`() {
        val projectDir = folder.newFolder("env-and-cli")
        val envGradleHome = folder.newFolder("env-gradle-home")
        File(envGradleHome, "gradle.properties").writeText("org.gradle.configuration-cache=true\n")
        val cliGradleHome = folder.newFolder("cli-gradle-home")
        File(cliGradleHome, "gradle.properties").writeText("org.gradle.configuration-cache=false\n")

        val envWithGradleHome = listOf("GRADLE_USER_HOME=${envGradleHome.absolutePath}")
        assertEquals(
            " -Dorg.gradle.configuration-cache=false",
            ConfigurationCacheCompatHelper.getDisableArgsIfEnabled(
                projectDir,
                "./gradlew assembleDebug",
                compileEnv = envWithGradleHome,
            ),
        )

        assertEquals(
            "",
            ConfigurationCacheCompatHelper.getDisableArgsIfEnabled(
                projectDir,
                "./gradlew assembleDebug -g \"${cliGradleHome.absolutePath}\"",
                compileEnv = envWithGradleHome,
            ),
        )

        assertEquals(
            "",
            ConfigurationCacheCompatHelper.getDisableArgsIfEnabled(
                projectDir,
                "./gradlew assembleDebug --gradle-user-home=${cliGradleHome.absolutePath}",
                compileEnv = envWithGradleHome,
            ),
        )

        assertEquals(
            "",
            ConfigurationCacheCompatHelper.getDisableArgsIfEnabled(
                projectDir,
                "./gradlew assembleDebug -Dgradle.user.home=${cliGradleHome.absolutePath}",
                compileEnv = envWithGradleHome,
            ),
        )
    }

    @Test
    fun `resolves project gradle properties from -p or --project-dir`() {
        val workspaceDir = folder.newFolder("workspace")
        val subProjectDir = File(workspaceDir, "android").apply { mkdirs() }
        File(subProjectDir, "gradle.properties").writeText("org.gradle.configuration-cache=true\n")

        assertEquals(
            " -Dorg.gradle.configuration-cache=false",
            ConfigurationCacheCompatHelper.getDisableArgsIfEnabled(
                workspaceDir,
                "./gradlew -p android assembleDebug",
                compileEnv = cleanEnvWithoutGradleUserHome,
            ),
        )
        assertEquals(
            " -Dorg.gradle.configuration-cache=false",
            ConfigurationCacheCompatHelper.getDisableArgsIfEnabled(
                workspaceDir,
                "./gradlew --project-dir=android assembleDebug",
                compileEnv = cleanEnvWithoutGradleUserHome,
            ),
        )
    }

    @Test
    fun `disables both new and legacy properties when both are effectively enabled`() {
        val projectDir = folder.newFolder("both-keys")
        File(projectDir, "gradle.properties").writeText("org.gradle.unsafe.configuration-cache=true\n")
        val userGradleDir = File(fakeUserHome, ".gradle").apply { mkdirs() }
        File(userGradleDir, "gradle.properties").writeText("org.gradle.configuration-cache=true\n")

        assertEquals(
            " -Dorg.gradle.configuration-cache=false -Dorg.gradle.unsafe.configuration-cache=false",
            ConfigurationCacheCompatHelper.getDisableArgsIfEnabled(
                projectDir,
                "./gradlew assembleDebug",
                compileEnv = cleanEnvWithoutGradleUserHome,
            ),
        )
    }

    @Test
    fun `skips user gradle properties when includeUserGradleProperties is false`() {
        val projectDir = folder.newFolder("remote-proj")
        val envGradleHome = folder.newFolder("host-gradle-home")
        File(envGradleHome, "gradle.properties").writeText("org.gradle.configuration-cache=true\n")
        val userGradleDir = File(fakeUserHome, ".gradle").apply { mkdirs() }
        File(userGradleDir, "gradle.properties").writeText("org.gradle.configuration-cache=true\n")

        assertEquals(
            "",
            ConfigurationCacheCompatHelper.getDisableArgsIfEnabled(
                projectDir,
                "./gradlew assembleDebug",
                compileEnv = listOf("GRADLE_USER_HOME=${envGradleHome.absolutePath}"),
                includeUserGradleProperties = false,
            ),
        )

        File(projectDir, "gradle.properties").writeText("org.gradle.configuration-cache=true\n")
        assertEquals(
            " -Dorg.gradle.configuration-cache=false",
            ConfigurationCacheCompatHelper.getDisableArgsIfEnabled(
                projectDir,
                "./gradlew assembleDebug",
                compileEnv = listOf("GRADLE_USER_HOME=${envGradleHome.absolutePath}"),
                includeUserGradleProperties = false,
            ),
        )
    }

    @Test
    fun `explicit configuration cache flag in compile command suppresses auto-disable`() {
        val dir = folder.newFolder("explicit")
        File(dir, "gradle.properties").writeText("org.gradle.configuration-cache=true\n")

        listOf(
            "./gradlew assembleDebug -Dorg.gradle.configuration-cache=true",
            "./gradlew assembleDebug -Dorg.gradle.configuration-cache.problems=warn",
            "./gradlew assembleDebug --configuration-cache",
            "./gradlew assembleDebug --no-configuration-cache",
            "./gradlew assembleDebug --configuration-cache-problems=warn",
            "./gradlew assembleDebug -Dorg.gradle.unsafe.configuration-cache=true",
            "./gradlew assembleDebug -Dorg.gradle.unsafe.configuration-cache-problems=warn",
        ).forEach { command ->
            assertEquals(
                "Expected suppression for command: $command",
                "",
                ConfigurationCacheCompatHelper.getDisableArgsIfEnabled(
                    dir,
                    command,
                    compileEnv = cleanEnvWithoutGradleUserHome,
                ),
            )
        }
    }
}
