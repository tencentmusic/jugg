package com.sickworm.intellij.jugg.server

import com.sickworm.intellij.jugg.ai.mcp.McpJsonRpcResponse
import com.sickworm.intellij.jugg.ai.mcp.McpResultMapper
import com.sickworm.intellij.jugg.apk.ApkInfo
import com.sickworm.intellij.jugg.deploy.IDeviceAdb
import com.sickworm.intellij.jugg.deploy.api.Deploy
import com.sickworm.intellij.jugg.deploy.instrument.AndroidTestRunSpec
import com.sickworm.intellij.jugg.deploy.instrument.InstrumentCommandBuilder
import java.io.File

/** Simulates hot-update classes crossing host-pinned bridge contracts in a child classloader. */
class HotUpdateBridgeChildCaller : IDeviceAdb {

    override val displayName: String = "test-device"
    override val api: Int = 34
    override val serial: String = "emulator-5554"
    override val isOnline: Boolean = true

    override fun execAdbShellCmd(cmd: String): String = ""

    override fun execAdbShellCmdStreaming(
        cmd: String,
        lineConsumer: (String) -> Unit,
        cancelSignal: () -> Boolean,
    ): Int {
        lineConsumer(cmd)
        return if (cancelSignal()) 0 else 1
    }

    override fun push(from: File, to: String): Boolean = true

    override fun pull(from: String, to: File): Boolean = true

    override fun getDefaultLaunchActivity(apkFile: File): String? = null

    override fun getArch(packageName: String): String = "ARCH_64_BIT"

    override fun getProperty(name: String): String? = null

    fun callGetDeployArch(): Deploy.Arch {
        val arch = getDeployArch("com.example.app")
        check(arch in Deploy.Arch.entries)
        return arch
    }

    fun callExecAdbShellCmdStreaming(): Int {
        val deviceAdb: IDeviceAdb = this
        var captured = ""
        val exitCode = deviceAdb.execAdbShellCmdStreaming(
            cmd = "echo ok",
            lineConsumer = { line -> captured = line },
            cancelSignal = { true },
        )
        check(captured == "echo ok")
        return exitCode
    }

    fun createMcpJsonRpcErrorResponse(): McpJsonRpcResponse {
        return McpResultMapper().jsonRpcError(
            id = 1,
            errorCode = "INVALID_REQUEST",
            message = "bad request",
            jsonRpcCode = -32600,
        )
    }

    fun buildInstrumentCommand(spec: AndroidTestRunSpec): String {
        val testApk = ApkInfo(
            files = emptyList(),
            applicationId = "com.example.test",
            instrumentationTargetPackage = "com.example.app",
            instrumentationRunner = "com.example.Runner",
        )
        return InstrumentCommandBuilder.build(spec, testApk)
    }
}
