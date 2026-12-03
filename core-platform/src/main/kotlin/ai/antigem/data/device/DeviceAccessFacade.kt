package ai.antigem.data.device

import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import ai.antigem.data.adb.AdbConnectManager
import ai.antigem.data.admin.AntiGemDeviceAdminReceiver
import ai.antigem.data.automation.AndroidAutomation
import ai.antigem.data.automation.AutomationAccessibilityService

/**
 * Snapshot of Android device-level capabilities (ADB, Accessibility, Android Automation, DeviceAdmin),
 * completely decoupled from UI, ChatViewModel, and Agent backends.
 */
data class DeviceCapabilitySnapshot(
    val adbConnectedSerial: String?,
    val accessibilityEnabledInSettings: Boolean,
    val accessibilityServiceRunning: Boolean,
    val automationNotReadyReason: String?,
    val deviceAdminActive: Boolean
) {
    val isAdbConnected: Boolean get() = !adbConnectedSerial.isNullOrBlank()
    val isAutomationReady: Boolean get() = automationNotReadyReason == null
}

/**
 * Unified, UI-independent entry point for inspecting Android device capability readiness
 * from App UI, Agent/MCP bridges, and Terminal workflows.
 */
object DeviceAccessFacade {
    fun querySnapshot(context: Context): DeviceCapabilitySnapshot {
        val appContext = context.applicationContext
        val adbSerial = AdbConnectManager.state.value.connectedDevice?.serial
        val a11ySettings = runCatching { AndroidAutomation.isServiceEnabledInSettings(appContext) }.getOrDefault(false)
        val a11yRunning = AutomationAccessibilityService.instance != null
        val notReady = runCatching { AndroidAutomation.notReadyMessage(appContext) }.getOrNull()
        val adminActive = runCatching {
            val dpm = appContext.getSystemService(Context.DEVICE_POLICY_SERVICE) as? DevicePolicyManager
            val admin = ComponentName(appContext, AntiGemDeviceAdminReceiver::class.java)
            dpm?.isAdminActive(admin) == true
        }.getOrDefault(false)

        return DeviceCapabilitySnapshot(
            adbConnectedSerial = adbSerial,
            accessibilityEnabledInSettings = a11ySettings,
            accessibilityServiceRunning = a11yRunning,
            automationNotReadyReason = notReady,
            deviceAdminActive = adminActive
        )
    }

    fun automationNotReadyMessage(context: Context): String? =
        AndroidAutomation.notReadyMessage(context.applicationContext)
}
