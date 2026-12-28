package com.agclio.data.automation

import org.json.JSONArray
import org.json.JSONObject

internal object AutomationTools {
    val verifiable = setOf("android_tap", "android_type_text", "android_scroll", "android_swipe",
        "android_launch_app", "android_open_intent", "android_global_action", "android_press_key")

    private fun prop(type: String, description: String, enum: List<String>? = null) = JSONObject().apply {
        put("type", type); put("description", description)
        enum?.let { put("enum", JSONArray(it)) }
    }

    private fun tool(name: String, description: String, required: List<String> = emptyList(), vararg props: Pair<String, JSONObject>) = JSONObject().apply {
        put("name", name)
        put("description", description)
        put("inputSchema", JSONObject().apply {
            put("type", "object")
            put("properties", JSONObject().apply {
                props.forEach { (k, v) -> put(k, v) }
                if (name in verifiable) {
                    put("expected_text", prop("string",
                        "Wait up to five seconds for this text after the action."))
                    put("include_final_snapshot", prop("boolean",
                        "Default true. Use false with expected_text for final verification only. Keep true to continue with fresh IDs."))
                }
            })
            if (required.isNotEmpty()) put("required", JSONArray(required))
        })
    }

    private val elementId = "element_id" to prop("string", "Element id from the latest tree or action readback, e.g. e12 or bg1e12")

    private fun batchStep(): JSONObject {
        fun timeout(description: String) = prop("integer", description).put("minimum", 100).put("maximum", 5000)
        val args = JSONObject()
            .put("element_id", prop("string", "Current target for tap, type or scroll.").put("pattern", "^(bg[0-9]+)?e[0-9]+$"))
            .put("text", prop("string", "Replacement or exact wait text. Single line, up to 256 characters."))
            .put("append", prop("boolean", "Append when typing. Default false."))
            .put("submit", prop("boolean", "Submit after typing. Default false."))
            .put("direction", prop("string", "Scroll direction", listOf("up", "down", "left", "right")))
            .put("key", prop("string", "Key or chord for the current editor, e.g. ENTER."))
            .put("timeout_ms", timeout("Timeout for android_wait_for. Default 5000."))
        val guard = JSONObject()
            .put("expect_package", prop("string", "Current app package"))
            .put("expect_text", prop("string", "Wait for this exact text before tap, type, scroll or key steps."))
            .put("timeout_ms", timeout("Guard text timeout. Default 1500."))
        val fields = JSONObject()
            .put("tool", prop("string", "Step", listOf("android_tap", "android_type_text", "android_scroll", "android_wait_for", "android_press_key")))
            .put("args", prop("object", "Named arguments for the selected step").put("properties", args))
            .put("guard", prop("object", "Optional precondition").put("properties", guard))
        return JSONObject().put("type", "object").put("required", JSONArray(listOf("tool", "args")))
            .put("properties", fields)
    }

    fun tools(): JSONArray = JSONArray().apply {
        put(tool("android_get_status", "Phone state: screen size, app in front, screen on/locked, and whether screenshots and ADB are available."))
        put(tool("android_get_device_info",
            "Device details: battery (level, charging, temperature, health), device and Android build, RAM, storage, CPU, display, " +
                "network, audio volumes and ringer mode, brightness, airplane/Do Not Disturb/location state, locale, time zone and uptime.",
            emptyList(),
            "sections" to prop("string", "Comma-separated subset: battery, device, memory, storage, display, network, audio, system (default: all)")
        ))
        put(tool("android_get_ui_tree",
            "For requests to operate this Android phone, use compact=true to find controls, centers and current ids. " +
                "Use the full tree for hierarchy and all_windows=true for other windows.",
            emptyList(),
            "filter" to prop("string", "Match elements whose text, description, hint or resource id contains this (case-insensitive)"),
            "all_windows" to prop("boolean", "Include every window (status bar, keyboard, dialogs, other split-screen app). Default false"),
            "compact" to prop("boolean", "Use a short active-window snapshot with fresh element IDs. Default false. Requires unlocked screen."),
            "include_bounds" to prop("boolean", "Include full bounds as well as centers in compact output. Default false."),
            "since_snapshot" to prop("string", "Pass the previous token for a diff or full refresh. Follow old>new mappings and use the new ids."),
            "max_elements" to prop("integer", "Maximum elements to list (default 300, compact 120)")
        ))
        put(tool("android_batch",
            "Group steps for stable targets on one unlocked screen. Use the latest complete compact=true snapshot " +
                "with default options, including action readbacks. For bg IDs use ENTER on the focused editor for key steps. " +
                "Args: android_tap(element_id), android_type_text(element_id,text,append?,submit?), android_scroll(element_id,direction), " +
                "android_press_key(key), android_wait_for(text,timeout_ms optional). Use single actions for navigation. " +
                "Verify with a wait step or the final snapshot. On halt, report completed_steps and the reason.",
            listOf("snapshot", "steps"),
            "snapshot" to prop("string", "The latest compact snapshot token"),
            "steps" to prop("array", "Steps in order").apply {
                put("minItems", 1); put("maxItems", 20)
                put("items", batchStep())
            },
            "include_final_snapshot" to prop("boolean", "Default true. Use false when the final wait step verifies the goal. Keep true for fresh IDs.")
        ))
        put(tool("android_screenshot",
            "Screenshot of the whole screen as an image. Returns {is_sensitive: true, requires_human_takeover: true} if the app blocks screenshots (FLAG_SECURE). Tap coordinates are screen pixels; the result says how to convert if the image was scaled.",
            emptyList(),
            "max_width" to prop("integer", "Scale down to at most this width in pixels (default 720)"),
            "quality" to prop("integer", "JPEG quality 10-100 (default 60)")
        ))
        put(tool("android_tap", "Tap (or long-press) an element by id, or a point in screen pixels.", emptyList(),
            elementId,
            "x" to prop("number", "Screen x in pixels for coordinate taps"),
            "y" to prop("number", "Screen y in pixels for coordinate taps"),
            "long_press" to prop("boolean", "Hold for a long press")
        ))
        put(tool("android_type_text", "Type into a text field: the given element, or the focused field. Replaces its text unless append is true.",
            listOf("text"),
            "text" to prop("string", "Text to type"),
            elementId,
            "append" to prop("boolean", "Append to existing text"),
            "submit" to prop("boolean", "Press the keyboard's enter/search/send action afterwards")
        ))
        put(tool("android_scroll", "Scroll a list or page. direction is where to move the view: down shows content further down.",
            listOf("direction"),
            "direction" to prop("string", "Which way to scroll", listOf("up", "down", "left", "right")),
            elementId.first to prop("string", "Scrollable element (or a child of one) from the latest tree; omit to swipe across the middle of the screen"),
            "distance" to prop("number", "When swiping: fraction of the screen to move, 0.1-0.9 (default 0.5)")
        ))
        put(tool("android_swipe", "Swipe from one point to another in screen pixels (drag, pull to refresh, sliders).",
            listOf("x1", "y1", "x2", "y2"),
            "x1" to prop("number", "Start x"), "y1" to prop("number", "Start y"),
            "x2" to prop("number", "End x"), "y2" to prop("number", "End y"),
            "duration_ms" to prop("integer", "How long the swipe takes (default 300; longer = slower drag)")
        ))
        put(tool("android_global_action", "Main-screen system navigation: back, home, recent apps, notification shade, quick settings, power menu, lock screen, split screen.",
            listOf("action"),
            "action" to prop("string", "Action", listOf("back", "home", "recents", "notifications", "quick_settings", "power_dialog", "lock_screen", "split_screen"))
        ))
        put(tool("android_list_apps", "List installed apps that can be opened, as label and package name.", emptyList(),
            "filter" to prop("string", "Match apps whose label or package contains this")
        ))
        put(tool("android_launch_app", "Open an app by package name or by its label.", emptyList(),
            "package" to prop("string", "Package name, e.g. com.android.settings"),
            "name" to prop("string", "App label as shown in the launcher, e.g. Settings")
        ))
        put(tool("android_open_intent", "Open a known link or settings action directly on the selected display. Specify package to choose a handler and expected_text to verify the destination.",
            emptyList(),
            "action" to prop("string", "Intent action (default android.intent.action.VIEW)"),
            "uri" to prop("string", "Data URI"),
            "package" to prop("string", "Open in this app")
        ))
        put(tool("android_wait_for", "Wait for text to appear or disappear on the selected display. On the main screen omit text to wait for idle.", emptyList(),
            "text" to prop("string", "Text or description to wait for"),
            "gone" to prop("boolean", "Wait for the text to disappear instead"),
            "timeout_ms" to prop("integer", "Give up after this long (default 5000, max 30000)")
        ))
        put(tool("android_press_key", "On an independent display use ENTER on the focused editor. On the main display press a hardware or keyboard key, e.g. ENTER, DEL, VOLUME_UP, POWER, MEDIA_PLAY_PAUSE, or a key code number. BACK, HOME and APP_SWITCH work without ADB; other keys use Shizuku or ADB.",
            listOf("key"),
            "key" to prop("string", "Key name (KEYCODE_ prefix optional) or key code")
        ))
        put(tool("android_install_apk", "Install an APK via ADB or a Shizuku-readable file in /data/local/tmp.", listOf("path"),
            "path" to prop("string", "APK path, absolute or relative to the terminal home")
        ))
        put(tool("android_uninstall_app", "Uninstall an app. Uses Shizuku or ADB, otherwise opens the system dialog.",
            listOf("package"),
            "package" to prop("string", "Package name"),
            "keep_data" to prop("boolean", "Keep the app's data and cache (Shizuku or ADB)")
        ))
        put(tool("android_force_stop_app", "Force-stop an app. Uses Shizuku or ADB.", listOf("package"),
            "package" to prop("string", "Package name")
        ))
        put(tool("android_adb_shell", "Run an Android shell command on this phone (shell user: pm, am, settings, dumpsys, input, cmd, svc, wm…). Uses Shizuku or ADB.",
            listOf("command"),
            "command" to prop("string", "Shell command"),
            "timeout_seconds" to prop("integer", "Default 30, max 60 via Shizuku or 300 via ADB")
        ))
    }
}
