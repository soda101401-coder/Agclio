package ai.antigem.data.adb

/** Only a successful ADB listing is evidence of which devices are connected. */
sealed interface AdbDeviceInventory {
    data object Pending : AdbDeviceInventory
    data object Unavailable : AdbDeviceInventory
    data object Failed : AdbDeviceInventory
    data class Checked(val devices: List<AdbConnectManager.Device>) : AdbDeviceInventory
}

internal fun parseAdbDeviceInventory(exitCode: Int, output: String): AdbDeviceInventory {
    if (exitCode != 0) return AdbDeviceInventory.Failed
    val lines = output.lineSequence().map(String::trim).iterator()
    while (lines.hasNext()) {
        if (lines.next() == "List of devices attached") {
            val devices = lines.asSequence()
                .filter { it.isNotEmpty() && !it.startsWith("*") }
                .mapNotNull { line ->
                    line.split(Regex("\\s+")).takeIf { it.size >= 2 }?.let { AdbConnectManager.Device(it[0], it[1]) }
                }
                .toList()
            return AdbDeviceInventory.Checked(devices)
        }
    }
    return AdbDeviceInventory.Failed
}
