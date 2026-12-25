package com.sickworm.intellij.jugg.deploy

import com.sickworm.intellij.jugg.jvmti_agent.BuildConfig
import com.sickworm.intellij.jugg.mock.RequiresDeviceChecker
import com.sickworm.intellij.jugg.mock.RequiresDeviceSystemCommandRunner
import com.sickworm.intellij.jugg.mock.logger
import com.sickworm.intellij.jugg.mock.projectInfo
import org.junit.Assume
import org.junit.Test
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class JuggJvmtiAgentManagerTest {

    @Test
    fun test() {
        Assume.assumeFalse(
            "Device tests disabled by JUGG_TEST_SKIP_DEVICE",
            System.getenv("JUGG_TEST_SKIP_DEVICE").toBoolean(),
        )
        RequiresDeviceChecker(RequiresDeviceSystemCommandRunner()).ensureDevice()

        val adb = CmdAdb(logger)

        val agentName = "${BuildConfig.AGENT_VERSION}-jugg_jvmti_agent.so"
        val agentDestPath = "code_cache/startup_agents/$agentName"

        val manager = JuggJvmtiAgentManager(adb, logger)
        val result2 = manager.pushAgentToApp(projectInfo.packageName)
        assertTrue(result2)
        val result3 = adb.execAdbShellCmd("run-as ${projectInfo.packageName} ls $agentDestPath")
        assertFalse(result3.contains("No such file or directory"))
        assertTrue(result3.contains(agentName))
    }

    @Test
    fun `prepareProbeAgent copies ABI matched agent into jugg_probe without touching startup_agents`() {
        val executedCmds = mutableListOf<String>()
        val fakeAdb = object : IDeviceAdb {
            override val displayName: String = "fake"
            override val api: Int = 34
            override val serial: String = "fake-1"
            override val isOnline: Boolean = true

            override fun execAdbShellCmd(cmd: String): String {
                executedCmds.add(cmd)
                return when {
                    cmd.contains("wc -c") -> "success"
                    cmd.startsWith("am attach-agent ") -> "success"
                    else -> "success"
                }
            }

            override fun execAdbShellScript(cmd: String): String {
                executedCmds.add(cmd)
                return when {
                    cmd.contains("__JUGG_RUN_AS_OK__") ->
                        "__JUGG_RUN_AS_OK__:10123\n__JUGG_RUN_AS_CONTEXT__:u:object_r:app_data_file:s0|u:object_r:app_data_file:s0"
                    else -> "success"
                }
            }

            override fun push(from: File, to: String): Boolean = true
            override fun pull(from: String, to: File): Boolean = true
            override fun getDefaultLaunchActivity(apkFile: File): String? = null
            override fun getArch(packageName: String): String = "ARCH_64_BIT"
            override fun getProperty(name: String): String? = null
        }

        val manager = JuggJvmtiAgentManager(fakeAdb, logger)
        val path64 = manager.prepareProbeAgent("com.example.demo", appArch = "ARCH_64_BIT")
        assertEquals(
            "/data/data/com.example.demo/code_cache/jugg_probe/${BuildConfig.AGENT_VERSION}-jugg_jvmti_agent.so",
            path64,
        )

        val path32 = manager.prepareProbeAgent("com.example.demo", appArch = "ARCH_32_BIT")
        assertEquals(
            "/data/data/com.example.demo/code_cache/jugg_probe/${BuildConfig.AGENT_VERSION}-jugg_jvmti_agent_alt.so",
            path32,
        )

        assertTrue(executedCmds.none { it.contains("startup_agents") })
        assertTrue(executedCmds.none { it.contains("cp -f ") })
        assertTrue(executedCmds.any { it.contains("if [ -f ") && it.contains("mv -f ") && it.contains("jugg_jvmti_agent.so") && it.contains("code_cache/jugg_probe/") })
        assertTrue(executedCmds.any { it.contains("if [ -f ") && it.contains("mv -f ") && it.contains("jugg_jvmti_agent_alt.so") && it.contains("code_cache/jugg_probe/") })

        val attached = manager.attachProbeAgent(4321, path64!!)
        assertTrue(attached)
        assertTrue(executedCmds.any { it.contains("am attach-agent 4321 $path64=jugg_probe_init") })
    }
}
