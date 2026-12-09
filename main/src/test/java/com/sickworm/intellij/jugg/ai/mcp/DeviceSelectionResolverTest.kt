package com.sickworm.intellij.jugg.ai.mcp

import com.sickworm.intellij.jugg.apk.ApkInfo
import com.sickworm.intellij.jugg.deploy.IDeployTargetManager
import com.sickworm.intellij.jugg.deploy.IDeviceAdb
import com.sickworm.intellij.jugg.deploy.api.IDevice
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.Mockito

class DeviceSelectionResolverTest {
    @Test
    fun testExplicitSerialSelectsExactOnlineDevice() {
        val first = device("device-1")
        val second = device("device-2")
        val manager = FakeDeployTargetManager(listOf(first), listOf(first, second))

        val result = DeviceSelectionResolver().resolve(manager, "device-2")

        assertTrue(result is DeviceSelectionResult.Selected)
        assertEquals(second, (result as DeviceSelectionResult.Selected).device)
    }

    @Test
    fun testExplicitSerialDoesNotFallbackToSelectedDevice() {
        val selected = device("device-1")
        val manager = FakeDeployTargetManager(listOf(selected), listOf(selected))

        val result = DeviceSelectionResolver().resolve(manager, "missing")

        assertTrue(result is DeviceSelectionResult.NoDevice)
        assertTrue((result as DeviceSelectionResult.NoDevice).messageDetail.contains("missing"))
    }

    @Test
    fun testMultipleSelectedDevicesRequireExplicitSerialWithoutAdbAdapter() {
        val first = device("device-1")
        val second = device("device-2")
        val manager = FakeDeployTargetManager(listOf(first, second), listOf(first, second))

        val result = DeviceSelectionResolver().resolve(manager)

        assertTrue(result is DeviceSelectionResult.MultipleDevices)
        result as DeviceSelectionResult.MultipleDevices
        assertTrue(result.messageDetail.contains("--serial"))
    }

    @Test
    fun testOfflineConnectedDeviceDoesNotCauseMultipleDevices() {
        val online = device("device-online", isOnline = true)
        val offline = device("device-offline", isOnline = false)
        val manager = FakeDeployTargetManager(emptyList(), listOf(online, offline))

        val result = DeviceSelectionResolver().resolve(manager)

        assertTrue("Expected Selected(online), got $result", result is DeviceSelectionResult.Selected)
        assertEquals(online, (result as DeviceSelectionResult.Selected).device)
    }

    @Test
    fun testOfflineSelectedDeviceIsFilteredOutWhenOnlineDeviceExists() {
        val online = device("device-online", isOnline = true)
        val offline = device("device-offline", isOnline = false)

        val offlineOnlySelected = FakeDeployTargetManager(listOf(offline), listOf(online, offline))
        val offlineOnlyResult = DeviceSelectionResolver().resolve(offlineOnlySelected)
        assertTrue("Expected Selected(online), got $offlineOnlyResult", offlineOnlyResult is DeviceSelectionResult.Selected)
        assertEquals(online, (offlineOnlyResult as DeviceSelectionResult.Selected).device)

        val mixedSelected = FakeDeployTargetManager(listOf(online, offline), listOf(online, offline))
        val mixedResult = DeviceSelectionResolver().resolve(mixedSelected)
        assertTrue("Expected Selected(online), got $mixedResult", mixedResult is DeviceSelectionResult.Selected)
        assertEquals(online, (mixedResult as DeviceSelectionResult.Selected).device)
    }

    @Test
    fun testOnlyOfflineDeviceConnectedReturnsNoDevice() {
        val offline = device("device-offline", isOnline = false)

        val selectedOffline = FakeDeployTargetManager(listOf(offline), listOf(offline))
        assertTrue(
            "Expected NoDevice when only offline device is selected, got ${DeviceSelectionResolver().resolve(selectedOffline)}",
            DeviceSelectionResolver().resolve(selectedOffline) is DeviceSelectionResult.NoDevice,
        )

        val unselectedOffline = FakeDeployTargetManager(emptyList(), listOf(offline))
        assertTrue(
            "Expected NoDevice when only offline device is connected, got ${DeviceSelectionResolver().resolve(unselectedOffline)}",
            DeviceSelectionResolver().resolve(unselectedOffline) is DeviceSelectionResult.NoDevice,
        )
    }

    @Test
    fun testResolveReturnsNoDeviceWhenSelectedDevicesThrows() {
        val online = device("device-2")
        val manager = Mockito.mock(IDeployTargetManager::class.java)
        Mockito.`when`(manager.getSelectedDevices())
            .thenThrow(IllegalStateException("Selected device dev-offline is not online."))
        Mockito.`when`(manager.getConnectedDevices()).thenReturn(listOf(online))

        val result = DeviceSelectionResolver().resolve(manager)

        assertTrue(result is DeviceSelectionResult.NoDevice)
        assertTrue((result as DeviceSelectionResult.NoDevice).messageDetail.contains("dev-offline"))
    }

    private fun device(serial: String, isOnline: Boolean = true): IDevice {
        return Mockito.mock(IDevice::class.java).also {
            Mockito.`when`(it.serialNumber).thenReturn(serial)
            Mockito.`when`(it.isOnline).thenReturn(isOnline)
        }
    }

    private class FakeDeployTargetManager(
        private val selected: List<IDevice>,
        private val connected: List<IDevice>,
    ) : IDeployTargetManager {
        override fun setApks(apks: List<ApkInfo>) = Unit
        override fun getApks(): List<ApkInfo> = emptyList()
        override fun getSelectedDevices(): List<IDevice> = selected
        override fun getConnectedDevices(): List<IDevice> = connected
        override fun createDeviceAdb(device: IDevice): IDeviceAdb = throw UnsupportedOperationException()
        override fun startApp(device: IDevice): Boolean = false
        override fun restartApp(device: IDevice): Boolean = false
        override fun stopApp(device: IDevice): Boolean = false
        override fun isAppForeground(device: IDevice): Boolean = false
        override fun getPackageName(): String = "com.example"
    }
}
