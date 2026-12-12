package com.sickworm.intellij.jugg.gradle.compile

import com.sickworm.intellij.jugg.compiler.BuildTarget
import com.sickworm.intellij.jugg.ide.bean.JuggSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class SshAndRsyncCommandTest {

    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun `RsyncCommand masks password, accepts host key prompt, and skips sshpass for existing key file`() {
        val keyFile = folder.newFile("id_test_key")
        assertEquals("", RsyncCommand.getSshPathArg(keyFile.absolutePath))
        assertEquals("", RsyncCommand.getSshPathArg(""))
        assertEquals("", RsyncCommand.getSshPathArg(null))

        val cmd = RsyncFetchOutputCommand(
            password = "s3cr3tPassword!",
            remoteSshPort = 2222,
            keyPathList = listOf("/keys/id_rsa"),
            outputApkPath = "user@host:/remote/app.apk",
            remoteToLocalClasspathPath = "/local/out",
        )
        val safe = cmd.getPrintSafeCommand(isNeedSetChineseLanguage = false, isWindows = false)
        assertFalse("Password must be masked in print-safe command: $safe", safe.contains("s3cr3tPassword!"))
        assertTrue(safe.contains("-p 2222"))
        assertTrue(safe.contains("-i /keys/id_rsa"))
        assertEquals("yes", cmd.getInput("Are you sure you want to continue connecting (yes/no/[fingerprint])?"))
        assertNull(cmd.getInput("normal rsync progress line"))
    }

    @Test
    fun `IftSyncCommand handles interactive prompts, status tracking, rsync cancel, and login interrupts`() {
        val cmd = FetchOutputCommand("/remote/app.apk", "/local/out")

        assertEquals("1", cmd.getInput("Login With User:"))
        assertEquals("2", cmd.getInput("Online Devices:"))
        assertEquals(
            IGradleCompileClient.Error.ERROR_NEED_LOGIN_IFT_USER,
            cmd.shouldInterrupted(':'.code, StringBuilder("Username:")),
        )
        assertEquals(
            IGradleCompileClient.Error.ERROR_NEED_LOGIN_IFT_PASSWORD,
            cmd.shouldInterrupted(':'.code, StringBuilder("Pin+Token:")),
        )
        assertNull(cmd.shouldInterrupted('x'.code, StringBuilder("Username:")))

        // Task done sets SUCCESS, which a later failure overrides.
        cmd.getInput("sync task done")
        assertEquals(
            IGradleCompileClient.Error.SUCCESS,
            cmd.hasFinishWithResult("(Jugg) FetchOutputCommand result: 0"),
        )

        val failedCmd = FetchOutputCommand("/remote/app.apk", "/local/out")
        failedCmd.getInput("set device failed: no device online")
        failedCmd.getInput("task done")
        assertEquals(
            IGradleCompileClient.Error.ERROR_FAILED,
            failedCmd.hasFinishWithResult("(Jugg) FetchOutputCommand result: 0"),
        )

        val canceledCmd = FetchOutputCommand("/remote/app.apk", "/local/out")
        assertEquals(
            IGradleCompileClient.Error.ERROR_CANCELED,
            canceledCmd.hasFinishWithResult("rsync error: received SIGINT"),
        )
    }

    @Test
    fun `FindOutputCommand splits Unix and Windows paths and extracts APK_ECHO result`() {
        val unixCmd = FindOutputCommand("/remote/proj", "app/build/outputs/apk/debug/*.apk")
        assertEquals("app/build/outputs/apk/debug/", unixCmd.findPath)
        assertEquals("*.apk", unixCmd.findName)

        val winCmd = FindOutputCommand("/remote/proj", "app\\build\\outputs\\app-debug.apk")
        assertEquals("app\\build\\outputs\\", winCmd.findPath)
        assertEquals("app-debug.apk", winCmd.findName)

        val plainCmd = FindOutputCommand("/remote/proj", "app-debug.apk")
        assertEquals("", plainCmd.findPath)
        assertEquals("app-debug.apk", plainCmd.findName)

        unixCmd.getInput("(Jugg) find apk result: ./app/build/outputs/apk/debug/app-debug.apk")
        assertEquals("./app/build/outputs/apk/debug/app-debug.apk", unixCmd.apkPath)
    }

    @Test
    fun `CompileProjectCommand adds Windows drive switch and escapes special characters in library test tasks`() {
        val localDir = folder.newFolder("win-proj")
        val cmd = CompileProjectCommand(
            compileCommand = "./gradlew :app:assembleDebug",
            projectPath = "D:\\workspace\\demo",
            initGradleFileRelativePath = "build\\jugg\\init.gradle",
            localProjectPath = localDir.path,
            buildTarget = BuildTarget.ANDROID_TEST,
            libraryTestApkGradleTasks = listOf(":lib\$a:assemble`b\"c\\d"),
        )

        val winCommand = cmd.getCommand(isNeedSetChineseLanguage = false, isWindows = true)
        assertTrue("Expected Windows drive switch prefix: $winCommand", winCommand.startsWith("D: && "))
        assertTrue(winCommand.contains("--console=plain"))
        assertTrue(winCommand.contains("-Pjugg.buildTarget=ANDROID_TEST"))
        assertTrue(
            "Special shell chars must be escaped in -Pjugg.libraryTestTasks: $winCommand",
            winCommand.contains("\"-Pjugg.libraryTestTasks=:lib\\\$a:assemble\\`b\\\"c\\\\d\""),
        )
        if (JuggSettings.isEnableInjectGradleCompile) {
            assertTrue(winCommand.contains("-I \"build/jugg/init.gradle\""))
        }
    }

    @Test
    fun `CompileProjectCommand honors GRADLE_USER_HOME locally and ignores host user properties when remote`() {
        val localDir = folder.newFolder("proj-cc")
        val gradleUserHome = folder.newFolder("custom-gradle-home")
        File(gradleUserHome, "gradle.properties").writeText("org.gradle.configuration-cache=true\n")
        val env = listOf("GRADLE_USER_HOME=${gradleUserHome.absolutePath}")

        val localCmd = CompileProjectCommand(
            compileCommand = "./gradlew :app:assembleDebug",
            projectPath = localDir.path,
            initGradleFileRelativePath = "build/jugg/init.gradle",
            compileEnv = env,
        ).baseCommand
        assertTrue(
            "Local command should disable configuration cache from GRADLE_USER_HOME: $localCmd",
            localCmd.contains("-Dorg.gradle.configuration-cache=false"),
        )

        val remoteCmd = CompileProjectCommand(
            compileCommand = "./gradlew :app:assembleDebug",
            projectPath = "/remote/workspace/proj",
            initGradleFileRelativePath = "build/jugg/init.gradle",
            localProjectPath = localDir.path,
            compileEnv = env,
            isRemote = true,
        ).baseCommand
        assertFalse(
            "Remote command must not read host GRADLE_USER_HOME gradle.properties: $remoteCmd",
            remoteCmd.contains("-Dorg.gradle.configuration-cache=false"),
        )

        File(localDir, "gradle.properties").writeText("org.gradle.configuration-cache=true\n")
        val remoteWithProjectPropCmd = CompileProjectCommand(
            compileCommand = "./gradlew :app:assembleDebug",
            projectPath = "/remote/workspace/proj",
            initGradleFileRelativePath = "build/jugg/init.gradle",
            localProjectPath = localDir.path,
            compileEnv = env,
            isRemote = true,
        ).baseCommand
        assertTrue(
            "Remote command should still honor synced project gradle.properties: $remoteWithProjectPropCmd",
            remoteWithProjectPropCmd.contains("-Dorg.gradle.configuration-cache=false"),
        )
    }
}
