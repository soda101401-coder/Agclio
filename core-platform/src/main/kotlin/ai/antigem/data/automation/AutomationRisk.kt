package ai.antigem.data.automation

/** The policy sees the phone's current labels, never an agent-supplied risk rating. */
internal object AutomationRisk {
    private val camelCase = Regex("([a-z])([A-Z])")
    private val sensitive = Regex(
        """发送|转账|支付|付款|下单|购买|订阅|删除|清空|抹除|卸载|安装|重置|永久|授权|允许|同意|发布|提交|分享|确认|确定|开启|启用|拨号|呼叫|答应|全自动|自动执行|\b(enable|confirm|approve|accept|call|send|transfer|pay|purchase|buy|order|subscribe|delete|erase|clear data|uninstall|install|reset|grant|allow|authorize|publish|submit|share|post|fully automatic)\b""",
        RegexOption.IGNORE_CASE
    )

    fun needsApproval(tool: String, label: String = "", submit: Boolean = false): Boolean = when (tool) {
        "android_get_status", "android_get_device_info", "android_get_ui_tree", "android_screenshot",
        "android_list_apps", "android_wait_for", "android_launch_app", "android_scroll", "android_swipe" -> false
        "android_tap" -> label.isBlank() || sensitive.containsMatchIn(label.replace('_', ' ').replace(camelCase, "$1 $2"))
        "android_type_text" -> submit
        "android_press_key" -> label.uppercase().removePrefix("KEYCODE_") !in
            setOf("BACK", "HOME", "APP_SWITCH", "VOLUME_UP", "VOLUME_DOWN", "4", "3", "187", "24", "25")
        "android_global_action" -> label !in setOf("back", "home", "recents", "notifications", "quick_settings", "split_screen")
        else -> true
    }
}
