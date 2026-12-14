package ai.antigem.data.automation

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AutomationRiskTest {
    @Test fun navigationRunsWithoutPrompts() {
        for (tool in listOf("android_get_ui_tree", "android_scroll", "android_launch_app", "android_wait_for")) {
            assertFalse(tool, AutomationRisk.needsApproval(tool))
        }
        assertFalse(AutomationRisk.needsApproval("android_tap", "Search"))
        assertFalse(AutomationRisk.needsApproval("android_type_text"))
        assertFalse(AutomationRisk.needsApproval("android_press_key", "KEYCODE_BACK"))
    }

    @Test fun sensitiveOrUnidentifiedTapsRequireApproval() {
        for (label in listOf("", "确认支付", "全自动", "sendButton", "btn_delete", "Allow once", "开启")) {
            assertTrue(label, AutomationRisk.needsApproval("android_tap", label))
        }
    }

    @Test fun submissionsAndSystemChangesRequireApproval() {
        assertTrue(AutomationRisk.needsApproval("android_type_text", submit = true))
        assertTrue(AutomationRisk.needsApproval("android_press_key", "66"))
        for (tool in listOf("android_open_intent", "android_install_apk", "android_uninstall_app",
            "android_force_stop_app", "android_adb_shell", "unknown")) {
            assertTrue(tool, AutomationRisk.needsApproval(tool))
        }
    }
}
