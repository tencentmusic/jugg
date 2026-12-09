package com.sickworm.intellij.jugg.cmdline.standalone

import com.intellij.openapi.diagnostic.Logger
import com.sickworm.intellij.jugg.cmdline.SettingsFileRule
import com.sickworm.intellij.jugg.project.info.JuggProjectInfo
import com.sickworm.intellij.jugg.project.info.ModuleBuildPathInfo
import com.sickworm.intellij.jugg.project.info.ModuleInfo
import com.sickworm.intellij.jugg.project.info.ProjectInfoSerializer
import com.sickworm.intellij.jugg.project.info.Variant
import com.sickworm.intellij.jugg.project.runtime.CliRunConfigurationStore
import com.sickworm.intellij.jugg.project.runtime.JuggPathManager
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class StandaloneProjectInitializerTest {
    @get:Rule
    val settingsFileRule = SettingsFileRule()

    @get:Rule
    val temporaryFolder = TemporaryFolder()

    private val logger = Logger.getInstance("StandaloneProjectInitializerTest")

    @Test
    fun `initialize fetches flavored project info with help dry-run instead of assembleDebug`() {
        val projectDir = temporaryFolder.newFolder("flavored-project")
        val pathManager = JuggPathManager(projectDir)
        val fixtureJson = writeFlavoredProjectInfoFixture(projectDir, variant = "freeDebug")
        val argsFile = projectDir.resolve("invoked-args.txt")
        installFlavoredWrapperStubs(projectDir, fixtureJson, pathManager.gradleProjectInfoFile, argsFile)

        val result = StandaloneProjectInitializer(
            pathManager,
            StandaloneCompileEnvironmentSource(projectDir),
            logger,
        ).initialize()

        assertTrue(result.isSuccess, "Expected initialization to succeed on flavored project, got: ${result.message}")
        val args = argsFile.readLines()
        assertFalse("assembleDebug" in args, "Must not invoke hardcoded assembleDebug, got args: $args")
        assertTrue("help" in args, "Expected flavor-agnostic help task, got args: $args")
        assertTrue("--dry-run" in args, "Expected --dry-run, got args: $args")
        assertTrue("--no-daemon" in args, "Expected --no-daemon, got args: $args")
        assertTrue("--no-configure-on-demand" in args, "Expected --no-configure-on-demand, got args: $args")
        val initScriptIndex = args.indexOf("-I")
        assertTrue(initScriptIndex >= 0 && initScriptIndex + 1 < args.size, "Expected -I init script, got args: $args")
        assertEquals(
            pathManager.initGradleFilePath.path.replace('\\', '/'),
            args[initScriptIndex + 1].replace('\\', '/'),
        )

        val configuration = CliRunConfigurationStore(pathManager).loadCurrent()
        assertEquals("app", configuration?.moduleName)
        assertEquals("freeDebug", configuration?.variant)
        assertEquals("./gradlew :app:assembleFreeDebug", configuration?.compileCommand)
        assertEquals("app/build/outputs/apk/free/debug/*.apk", configuration?.outputApkName)
    }

    @Test
    fun `initialize repairs CRLF and non-executable gradlew when wrapper properties exist`() {
        assumeTrue(!isWindowsHost())
        val projectDir = temporaryFolder.newFolder("crlf-wrapper-project")
        val pathManager = JuggPathManager(projectDir)
        val fixtureJson = writeFlavoredProjectInfoFixture(projectDir, variant = "freeDebug")
        val argsFile = projectDir.resolve("invoked-args.txt")
        writeWrapperProperties(projectDir)
        projectDir.resolve("gradle/wrapper/gradle-wrapper.jar").writeBytes(byteArrayOf(1, 2, 3))
        installFlavoredWrapperStubs(
            projectDir,
            fixtureJson,
            pathManager.gradleProjectInfoFile,
            argsFile,
            useCrlfForUnixWrapper = true,
            unixExecutable = false,
        )
        val gradlew = projectDir.resolve("gradlew")
        assertFalse(gradlew.canExecute())
        assertTrue(gradlew.readBytes().contains('\r'.code.toByte()))

        val result = StandaloneProjectInitializer(
            pathManager,
            StandaloneCompileEnvironmentSource(projectDir),
            logger,
        ).initialize()

        assertTrue(result.isSuccess, "Expected initialization to succeed after repairing gradlew, got: ${result.message}")
        assertTrue(gradlew.canExecute(), "Expected gradlew to be marked executable")
        assertFalse(gradlew.readBytes().contains('\r'.code.toByte()), "Expected CRLF line endings in gradlew to be normalized to LF")
        assertEquals("./gradlew :app:assembleFreeDebug", CliRunConfigurationStore(pathManager).loadCurrent()?.compileCommand)
    }

    @Test
    fun `initialize fills missing wrapper launch files when wrapper properties exist`() {
        val projectDir = temporaryFolder.newFolder("missing-wrapper-project")
        val gradleUserHome = temporaryFolder.newFolder("gradle-user-home")
        val missingDist = temporaryFolder.root.resolve("nonexistent-gradle-dist.zip")
        val pathManager = JuggPathManager(projectDir)
        writeWrapperProperties(projectDir, distributionUrl = missingDist.toURI().toString().replace(":", "\\:"))
        assertFalse(projectDir.resolve("gradlew").exists())
        assertFalse(projectDir.resolve("gradlew.bat").exists())
        assertFalse(projectDir.resolve("gradle/wrapper/gradle-wrapper.jar").exists())

        val result = StandaloneProjectInitializer(
            pathManager,
            StandaloneCompileEnvironmentSource(projectDir, System.getenv() + ("GRADLE_USER_HOME" to gradleUserHome.absolutePath)),
            logger,
        ).initialize()

        assertFalse(result.isSuccess)
        assertTrue(projectDir.resolve("gradlew").isFile, "Expected missing gradlew to be repaired")
        if (!isWindowsHost()) {
            assertTrue(projectDir.resolve("gradlew").canExecute(), "Expected repaired gradlew to be executable")
        }
        assertTrue(projectDir.resolve("gradlew.bat").isFile, "Expected missing gradlew.bat to be repaired")
        assertTrue(
            projectDir.resolve("gradle/wrapper/gradle-wrapper.jar").isFile,
            "Expected missing gradle-wrapper.jar to be repaired",
        )
    }

    private fun writeFlavoredProjectInfoFixture(projectDir: File, variant: String): File {
        val moduleDir = projectDir.resolve("app")
        val app = ModuleInfo.virtualModule.copy(
            name = "app",
            moduleType = ModuleInfo.Type.Application,
            projectRootDir = projectDir,
            moduleRootDir = moduleDir,
            buildVariant = variant,
            variants = listOf(
                Variant(name = "freeDebug", signingConfigName = "debug"),
                Variant(name = "freeRelease", signingConfigName = null),
                Variant(name = "paidDebug", signingConfigName = "debug"),
                Variant(name = "paidRelease", signingConfigName = null),
            ),
            buildPathInfo = ModuleBuildPathInfo(projectDir, moduleDir, variant, buildDirRelativePath = "app/build"),
        )
        val fixture = temporaryFolder.newFile("fixture-${projectDir.name}-project-info.json")
        ProjectInfoSerializer(fixture, logger)
            .save(JuggProjectInfo(linkedMapOf("app" to app), agpR8Classpath = null))
        return fixture
    }

    private fun writeWrapperProperties(
        projectDir: File,
        distributionUrl: String = "https\\://services.gradle.org/distributions/gradle-8.5-bin.zip",
    ) {
        val wrapperDir = projectDir.resolve("gradle/wrapper")
        wrapperDir.mkdirs()
        wrapperDir.resolve("gradle-wrapper.properties").writeText(
            """
            distributionBase=GRADLE_USER_HOME
            distributionPath=wrapper/dists
            distributionUrl=$distributionUrl
            zipStoreBase=GRADLE_USER_HOME
            zipStorePath=wrapper/dists
            """.trimIndent() + "\n",
        )
    }

    private fun installFlavoredWrapperStubs(
        projectDir: File,
        fixtureJson: File,
        targetJson: File,
        argsFile: File,
        useCrlfForUnixWrapper: Boolean = false,
        unixExecutable: Boolean = true,
    ) {
        val lineEnding = if (useCrlfForUnixWrapper) "\r\n" else "\n"
        val unixScript = listOf(
            "#!/bin/sh",
            "printf '%s\\n' \"\$@\" > '${argsFile.absolutePath}'",
            "for arg in \"\$@\"; do",
            "  if [ \"\$arg\" = \"assembleDebug\" ]; then",
            "    echo \"Task 'assembleDebug' not found in root project.\" >&2",
            "    exit 1",
            "  fi",
            "done",
            "mkdir -p '${targetJson.parentFile.absolutePath}'",
            "cp '${fixtureJson.absolutePath}' '${targetJson.absolutePath}'",
            "exit 0",
        ).joinToString(lineEnding) + lineEnding
        projectDir.resolve("gradlew").apply {
            writeBytes(unixScript.toByteArray(Charsets.UTF_8))
            assertTrue(setExecutable(unixExecutable))
        }

        val batScript = listOf(
            "@echo off",
            "setlocal enabledelayedexpansion",
            "break > \"${argsFile.absolutePath}\"",
            ":loop",
            "if \"%~1\"==\"\" goto done",
            "echo %~1>>\"${argsFile.absolutePath}\"",
            "if \"%~1\"==\"assembleDebug\" (",
            "  echo Task 'assembleDebug' not found in root project. 1>&2",
            "  exit /b 1",
            ")",
            "shift",
            "goto loop",
            ":done",
            "if not exist \"${targetJson.parentFile.absolutePath}\" mkdir \"${targetJson.parentFile.absolutePath}\"",
            "copy /Y \"${fixtureJson.absolutePath}\" \"${targetJson.absolutePath}\" >NUL",
            "exit /b 0",
        ).joinToString("\r\n") + "\r\n"
        projectDir.resolve("gradlew.bat").writeText(batScript)
    }

    private fun isWindowsHost(): Boolean =
        System.getProperty("os.name").startsWith("Windows", ignoreCase = true)
}
