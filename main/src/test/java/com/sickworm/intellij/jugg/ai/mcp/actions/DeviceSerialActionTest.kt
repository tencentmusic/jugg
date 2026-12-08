package com.sickworm.intellij.jugg.ai.mcp.actions

import com.sickworm.intellij.jugg.ai.mcp.McpErrorCode
import com.sickworm.intellij.jugg.ai.mcp.McpToolStatus
import com.sickworm.intellij.jugg.deploy.IDeployStateManager
import com.sickworm.intellij.jugg.deploy.IDeployTargetManager
import com.sickworm.intellij.jugg.deploy.JuggDeployState
import com.sickworm.intellij.jugg.deploy.api.IDevice
import com.sickworm.intellij.jugg.deploy.api.AndroidVersion
import com.sickworm.intellij.jugg.deploy.run.IdeDeployState
import org.junit.Assert.assertEquals
import org.junit.Test
import org.mockito.Mockito

class DeviceSerialActionTest {
    @Test
    fun testDevicesReturnsOnlyExplicitOnlineSerial() {
        val first = device("device-1")
        val second = device("device-2")
        val manager = Mockito.mock(IDeployTargetManager::class.java)
        Mockito.`when`(manager.getConnectedDevices()).thenReturn(listOf(first, second))

        val result = DeviceListMcpToolAction().execute(
            mapOf("projectDir" to "/project", "serial" to "device-2"), runtime(manager),
        )

        assertEquals(McpToolStatus.OK, result.status)
        @Suppress("UNCHECKED_CAST")
        val devices = (result.data as Map<String, Any>)["devices"] as List<Map<String, Any>>
        assertEquals(listOf("device-2"), devices.map { it["serial"] })
        assertEquals(true, devices.single()["isSelected"])
    }

    @Test
    fun testDevicesReturnsNoDeviceForMissingExplicitSerial() {
        val device = device("device-1")
        val manager = Mockito.mock(IDeployTargetManager::class.java)
        Mockito.`when`(manager.getConnectedDevices()).thenReturn(listOf(device))

        val result = DeviceListMcpToolAction().execute(
            mapOf("projectDir" to "/project", "serial" to "missing"), runtime(manager),
        )

        assertEquals(McpToolStatus.ERROR, result.status)
        assertEquals(McpErrorCode.NO_DEVICE, result.errorCode)
    }

    @Test
    fun testDevicesReturnsNoDeviceForOfflineExplicitSerial() {
        val online = device("device-1", isOnline = true)
        val offline = device("device-offline", isOnline = false)
        val manager = Mockito.mock(IDeployTargetManager::class.java)
        Mockito.`when`(manager.getConnectedDevices()).thenReturn(listOf(online, offline))

        val result = DeviceListMcpToolAction().execute(
            mapOf("projectDir" to "/project", "serial" to "device-offline"), runtime(manager),
        )

        assertEquals(McpToolStatus.ERROR, result.status)
        assertEquals(McpErrorCode.NO_DEVICE, result.errorCode)
        @Suppress("UNCHECKED_CAST")
        val devices = (result.data as Map<String, Any>)["devices"] as List<Map<String, Any>>
        assertEquals(emptyList<Map<String, Any>>(), devices)
    }

    @Test
    fun testDevicesWithoutSerialListsBothOnlineAndOfflineDevices() {
        val online = device("device-1", isOnline = true)
        val offline = device("device-offline", isOnline = false)
        val manager = Mockito.mock(IDeployTargetManager::class.java)
        Mockito.`when`(manager.getSelectedDevices()).thenReturn(listOf(online))
        Mockito.`when`(manager.getConnectedDevices()).thenReturn(listOf(online, offline))

        val result = DeviceListMcpToolAction().execute(
            mapOf("projectDir" to "/project"), runtime(manager),
        )

        assertEquals(McpToolStatus.OK, result.status)
        @Suppress("UNCHECKED_CAST")
        val devices = (result.data as Map<String, Any>)["devices"] as List<Map<String, Any>>
        assertEquals(listOf("device-1", "device-offline"), devices.map { it["serial"] })
        assertEquals(listOf(true, false), devices.map { it["isOnline"] })
        assertEquals(listOf(true, false), devices.map { it["isSelected"] })
    }

    @Test
    fun testDevicesListsConnectedDevicesWhenSelectedDeviceIsUnavailable() {
        val device = device("device-1")
        val manager = Mockito.mock(IDeployTargetManager::class.java)
        Mockito.`when`(manager.getSelectedDevices()).thenThrow(IllegalStateException("Selected device is not online"))
        Mockito.`when`(manager.getConnectedDevices()).thenReturn(listOf(device))

        val result = DeviceListMcpToolAction().execute(
            mapOf("projectDir" to "/project"), runtime(manager),
        )

        assertEquals(McpToolStatus.OK, result.status)
        @Suppress("UNCHECKED_CAST")
        val devices = (result.data as Map<String, Any>)["devices"] as List<Map<String, Any>>
        assertEquals(listOf("device-1"), devices.map { it["serial"] })
        assertEquals(false, devices.single()["isSelected"])
    }

    @Test
    fun testStatusUsesExplicitDeviceState() {
        val target = device("device-2")
        val manager = Mockito.mock(IDeployTargetManager::class.java)
        Mockito.`when`(manager.getTargetDevices("device-2")).thenReturn(listOf(target))
        val stateManager = Mockito.mock(IDeployStateManager::class.java)
        Mockito.`when`(stateManager.updateDeployState(target)).thenReturn(
            JuggDeployState(
                state = JuggDeployState.State.READY_DEPLOY,
                msg = "device-2 ready",
                ideDeployState = IdeDeployState.ok,
            ),
        )

        val result = GetStatusMcpToolAction().execute(
            mapOf("projectDir" to "/project", "serial" to "device-2"), runtime(manager, stateManager),
        )

        assertEquals(McpToolStatus.OK, result.status)
        @Suppress("UNCHECKED_CAST")
        val data = result.data as Map<String, Any>
        assertEquals(true, data["hasDevice"])
        assertEquals("device-2 ready", data["stateMessage"])
        assertEquals(
            listOf(mapOf("serial" to "device-2", "name" to "device-2", "api" to 34)),
            data["targetDevices"],
        )
        Mockito.verify(stateManager).updateDeployState(target)
    }

    @Test
    fun testStatusReturnsDefaultTargetDevicesAndEmptyWhenNoDevice() {
        val selected = device("emulator-5554", name = "Pixel_6 [emulator-5554]", api = 35)
        val manager = Mockito.mock(IDeployTargetManager::class.java)
        Mockito.`when`(manager.hasDevice).thenReturn(true)
        Mockito.`when`(manager.getTargetDevices(null)).thenReturn(listOf(selected))
        val stateManager = Mockito.mock(IDeployStateManager::class.java)
        Mockito.`when`(stateManager.updateDeployState()).thenReturn(JuggDeployState.READY)

        val result = GetStatusMcpToolAction().execute(
            mapOf("projectDir" to "/project"), runtime(manager, stateManager),
        )

        assertEquals(McpToolStatus.OK, result.status)
        @Suppress("UNCHECKED_CAST")
        val data = result.data as Map<String, Any>
        assertEquals(
            listOf(mapOf("serial" to "emulator-5554", "name" to "Pixel_6 [emulator-5554]", "api" to 35)),
            data["targetDevices"],
        )

        val emptyManager = Mockito.mock(IDeployTargetManager::class.java)
        Mockito.`when`(emptyManager.hasDevice).thenReturn(false)
        Mockito.`when`(emptyManager.getTargetDevices(null)).thenReturn(emptyList())
        val emptyResult = GetStatusMcpToolAction().execute(
            mapOf("projectDir" to "/project"), runtime(emptyManager, stateManager),
        )
        @Suppress("UNCHECKED_CAST")
        val emptyData = emptyResult.data as Map<String, Any>
        assertEquals(emptyList<Map<String, Any>>(), emptyData["targetDevices"])
    }

    @Test
    fun testRestartReturnsTargetDevicesOnSuccessAndFailure() {
        val target = device("emulator-5554", name = "Pixel_6 [emulator-5554]", api = 35)
        val manager = Mockito.mock(IDeployTargetManager::class.java)
        Mockito.`when`(manager.getTargetDevices(null)).thenReturn(listOf(target))
        Mockito.`when`(manager.restartApp(target)).thenReturn(true)

        val okResult = RestartAppMcpToolAction().execute(
            mapOf("projectDir" to "/project"), runtime(manager),
        )
        assertEquals(McpToolStatus.OK, okResult.status)
        @Suppress("UNCHECKED_CAST")
        val okData = okResult.data as Map<String, Any>
        assertEquals(
            listOf(mapOf("serial" to "emulator-5554", "name" to "Pixel_6 [emulator-5554]", "api" to 35)),
            okData["targetDevices"],
        )

        Mockito.`when`(manager.restartApp(target)).thenReturn(false)
        val errResult = RestartAppMcpToolAction().execute(
            mapOf("projectDir" to "/project"), runtime(manager),
        )
        assertEquals(McpToolStatus.ERROR, errResult.status)
        @Suppress("UNCHECKED_CAST")
        val errData = errResult.data as Map<String, Any>
        assertEquals(
            listOf(mapOf("serial" to "emulator-5554", "name" to "Pixel_6 [emulator-5554]", "api" to 35)),
            errData["targetDevices"],
        )
    }

    @Test
    fun testWaitLogsIncludesTargetDevicesEvenOnMissingBaseline() {
        val target = device("RF8M82H39HD", name = "samsung-sm_n9750", api = 31)
        val adb = Mockito.mock(com.sickworm.intellij.jugg.deploy.IDeviceAdb::class.java).also {
            Mockito.`when`(it.serial).thenReturn("RF8M82H39HD")
            Mockito.`when`(it.isOnline).thenReturn(true)
        }
        val manager = Mockito.mock(IDeployTargetManager::class.java)
        Mockito.`when`(manager.getSelectedDevices()).thenReturn(listOf(target))
        Mockito.`when`(manager.getConnectedDevices()).thenReturn(listOf(target))
        Mockito.`when`(manager.createDeviceAdb(target)).thenReturn(adb)

        val result = WaitLogsMcpToolAction(
            timestampRegistry = com.sickworm.intellij.jugg.ai.mcp.util.LastDeployTimestampRegistry(),
        ).execute(
            mapOf("projectDir" to "/project", "marker" to "READY"),
            runtime(manager),
        )

        assertEquals(McpToolStatus.ERROR, result.status)
        assertEquals(McpErrorCode.NO_DEPLOY_BASELINE, result.errorCode)
        @Suppress("UNCHECKED_CAST")
        val data = result.data as Map<String, Any>
        assertEquals(
            listOf(mapOf("serial" to "RF8M82H39HD", "name" to "samsung-sm_n9750", "api" to 31)),
            data["targetDevices"],
        )
    }

    private fun runtime(
        manager: IDeployTargetManager,
        stateManager: IDeployStateManager? = null,
    ): com.sickworm.intellij.jugg.ai.mcp.IMcpRuntime {
        return object : com.sickworm.intellij.jugg.ai.mcp.TestMcpRuntime() {
            override val logger = com.intellij.openapi.diagnostic.Logger.getInstance("DeviceSerialActionTest")
            override val projectDir: String = "/project"
            override val deployTargetManager: IDeployTargetManager = manager
            override val deployStateManager: IDeployStateManager? = stateManager
            override val forceGradleCompileHelper = FakeForceGradleCompileHelper()
            override val juggConfigurationRunner = FakeJuggConfigurationRunner()
        }
    }

    private fun device(
        serial: String,
        isOnline: Boolean = true,
        name: String = serial,
        api: Int = 34,
    ): IDevice {
        return Mockito.mock(IDevice::class.java).also {
            Mockito.`when`(it.serialNumber).thenReturn(serial)
            Mockito.`when`(it.name).thenReturn(name)
            Mockito.`when`(it.isOnline).thenReturn(isOnline)
            Mockito.`when`(it.version).thenReturn(AndroidVersion(api))
        }
    }
}
