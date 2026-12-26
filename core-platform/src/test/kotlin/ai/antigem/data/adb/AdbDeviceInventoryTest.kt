package ai.antigem.data.adb

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class AdbDeviceInventoryTest {
    @Test
    fun successfulListingWithNoRowsIsConfirmedEmpty() {
        assertEquals(
            AdbDeviceInventory.Checked(emptyList()),
            parseAdbDeviceInventory(0, "List of devices attached\n\n")
        )
    }

    @Test
    fun failedCommandDoesNotConfirmZeroEvenWithPartialOutput() {
        for (exitCode in listOf(-1, 1, 124, 143)) {
            assertSame(
                AdbDeviceInventory.Failed,
                parseAdbDeviceInventory(exitCode, "List of devices attached\n")
            )
        }
    }

    @Test
    fun outputWithoutADeviceListingDoesNotConfirmZero() {
        assertSame(AdbDeviceInventory.Failed, parseAdbDeviceInventory(0, ""))
        assertSame(AdbDeviceInventory.Failed, parseAdbDeviceInventory(0, "error: cannot connect to daemon"))
    }

    @Test
    fun aFailedRefreshDoesNotLeaveAnOnlineDeviceActionable() {
        val previous = AdbConnectManager.State(
            deviceInventory = parseAdbDeviceInventory(0, "List of devices attached\nemulator-5554\tdevice\n")
        )
        assertEquals(AdbConnectManager.Device("emulator-5554", "device"), previous.connectedDevice)
        val afterFailure = previous.copy(deviceInventory = parseAdbDeviceInventory(143, ""))
        assertEquals(null, afterFailure.connectedDevice)
        assertSame(AdbDeviceInventory.Failed, afterFailure.deviceInventory)
    }

    @Test
    fun deviceRowsRemainAvailableWhenDaemonStarts() {
        assertEquals(
            AdbDeviceInventory.Checked(
                listOf(
                    AdbConnectManager.Device("emulator-5554", "device"),
                    AdbConnectManager.Device("192.0.2.1:5555", "offline")
                )
            ),
            parseAdbDeviceInventory(
                0,
                "* daemon started successfully\nList of devices attached\nemulator-5554\tdevice\n192.0.2.1:5555\toffline\n"
            )
        )
    }
}
