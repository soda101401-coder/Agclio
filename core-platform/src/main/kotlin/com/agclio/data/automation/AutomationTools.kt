package com.agclio.data.automation

import org.json.JSONArray
import org.json.JSONObject

internal enum class TapMode { SINGLE, LONG, DOUBLE }

internal fun tapMode(args: JSONObject): TapMode {
    val doubleTap = args.opt("double_tap") ?: false
    require(doubleTap is Boolean) { "double_tap must be a boolean." }
    val longPress = args.optBoolean("long_press")
    require(!doubleTap || !longPress) { "Choose either double_tap or long_press." }
    return when {
        doubleTap -> TapMode.DOUBLE
        longPress -> TapMode.LONG
        else -> TapMode.SINGLE
    }
}

internal fun wantsActionTree(args: JSONObject): Boolean {
    if (args.has("include_final_snapshot")) return args.optBoolean("include_final_snapshot", true)
    return !args.optBoolean("include_final_screenshot") &&
        (args.optString("expected_text").isBlank() || args.optString("since_snapshot").isNotBlank())
}

internal const val DEFAULT_SCROLL_SWIPE_DURATION_MS = 220L

internal fun scrollSwipeDurationMs(args: JSONObject): Long =
    args.optLong("duration_ms", DEFAULT_SCROLL_SWIPE_DURATION_MS).coerceIn(80L, 2_000L)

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
                    put("since_snapshot", prop("string", "Optional prior compact token for incremental final readback. Use only new IDs."))
                    put("expected_text", prop("string",
                        "Wait up to five seconds for this text after the action."))
                    put("include_final_snapshot", prop("boolean",
                        "Default true except for screenshots or expected_text alone. Set true for fresh IDs. A since_snapshot token requests a tree unless taking a screenshot."))
                    put("include_final_screenshot", prop("boolean",
                        "Default false. When true, return a fresh screenshot + frame_id in the same turn after the action (skips UI tree unless include_final_snapshot=true)."))
                }
            })
            if (required.isNotEmpty()) put("required", JSONArray(required))
        })
    }

    // Only AndroidPhoneHost has a verified native owner and display-turn binding.
    fun displayTool() = tool("android_display",
        "Manage the independent secondary display. For background work call start yourself, then launch an app. " +
            "Reuse the display across steps and stop it when finished unless asked to keep it. " +
            "A user-opened display stays under user control. Never fall back to main on failure.",
        listOf("action"),
        "action" to prop("string", "status checks the mode, start opens or reuses, stop releases your display and selects main.",
            listOf("status", "start", "stop")),
    )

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
            "Read controls, centers and fresh element ids with compact=true. Compact reads skip unimportant layouts. Use the full tree for missing labels, hierarchy and all_windows=true for overlays.",
            emptyList(),
            "filter" to prop("string", "Match elements whose text, description, hint or resource id contains this (case-insensitive)"),
            "all_windows" to prop("boolean", "Include every window (status bar, keyboard, dialogs, other split-screen app). Default false"),
            "compact" to prop("boolean", "Use a short active-window snapshot with fresh element IDs. Default false. Requires unlocked screen."),
            "include_bounds" to prop("boolean", "Include full bounds as well as centers in compact output. Default false."),
            "since_snapshot" to prop("string", "Pass the previous token for a diff or full refresh. Follow old>new mappings and use the new ids."),
            "max_elements" to prop("integer", "Maximum elements to list (default 300, compact 120)")
        ))
        put(tool("android_batch",
            "Run sequential steps on one unlocked screen using the latest compact=true snapshot token (including snapshots returned by prior actions). " +
                "Use single actions for page navigation, and verify with a wait step or final snapshot.",
            listOf("snapshot", "steps"),
            "snapshot" to prop("string", "The latest compact snapshot token"),
            "steps" to prop("array", "Steps in order").apply {
                put("minItems", 1); put("maxItems", 20)
                put("items", batchStep())
            },
            "include_final_snapshot" to prop("boolean", "Default true except when the last step is android_wait_for. Set true for fresh IDs.")
        ))
        put(tool("android_screenshot",
            "Screenshot of the selected display as an image. Returns {is_sensitive: true, requires_human_takeover: true} if the app blocks screenshots (FLAG_SECURE). Tap coordinates are display pixels; the result notes any scaling.",
            emptyList(),
            "region" to prop("array", "Optional [x,y,width,height] in display pixels before scaling. Use frame_id and image_coordinates=true with the result.")
                .put("items", JSONObject().put("type","integer").put("minimum", 0)).put("minItems", 4).put("maxItems", 4),
            "max_width" to prop("integer", "Scale down to at most this width in pixels (default 720)"),
            "quality" to prop("integer", "JPEG quality 10-100 (default 60)")
        ))
        put(tool("android_annotate", "Main display only. Mark a control without touching it. Marks clear on window change, touch or after 8 seconds.",
            listOf("action"),
            "action" to prop("string", "Use element_id or x,y for circle, pointer or label.", listOf("circle","pointer","draw","label","announce","clear")),
            elementId,
            "x" to prop("number", "Horizontal pixel coordinate"),
            "y" to prop("number", "Vertical pixel coordinate"),
            "radius" to prop("number", "Circle radius in display pixels"),
            "points" to prop("array", "Draw a path [x1,y1,x2,y2,...]").put("items", JSONObject().put("type","number")).put("minItems",4).put("maxItems",512),
            "text" to prop("string", "Required for label and announce").put("maxLength",160),
            "color" to prop("string", "Ink color, e.g. red, yellow, blue"),
            "frame_id" to prop("string", "Frame from android_screenshot"),
            "image_coordinates" to prop("boolean", "Map image pixels using frame_id")
        ))
        put(tool("android_tap", "Tap, double-tap or long-press an element by id or screen pixels. Returns the updated compact snapshot by default.", emptyList(),
            elementId,
            "x" to prop("number", "Screen x in pixels (or image x when image_coordinates=true)"),
            "y" to prop("number", "Screen y in pixels (or image y when image_coordinates=true)"),
            "frame_id" to prop("string", "Optional frame id from android_screenshot to verify the screen has not changed"),
            "image_coordinates" to prop("boolean", "When true with frame_id, treat x/y as screenshot image pixels and auto-scale to display pixels"),
            "double_tap" to prop("boolean", "Two taps in one gesture. Cannot be combined with long_press."),
            "long_press" to prop("boolean", "Hold for a long press")
        ))
        put(tool("android_type_text", "Type into an element or focused text field (replaces text unless append is true). Returns the updated compact snapshot by default.",
            listOf("text"),
            "text" to prop("string", "Text to type"),
            elementId,
            "append" to prop("boolean", "Append to existing text"),
            "submit" to prop("boolean", "Press the keyboard's enter/search/send action afterwards")
        ))
        put(tool("android_scroll", "Scroll a list or page (down reveals lower content). Returns the updated compact snapshot by default.",
            listOf("direction"),
            "direction" to prop("string", "Which way to scroll", listOf("up", "down", "left", "right")),
            elementId.first to prop("string", "Scrollable element (or a child of one) from the latest tree; omit to swipe across the middle of the screen"),
            "distance" to prop("number", "When swiping: fraction of the screen to move, 0.1-0.9 (default 0.5)"),
            "duration_ms" to prop("integer", "When swiping: swipe duration in ms, 80-2000 (default 220)"),
            "frame_id" to prop("string", "Optional frame id from android_screenshot to guard against stale or duplicate blind scrolls")
        ))
        put(tool("android_swipe", "Swipe between two points in screen pixels (drag, pull to refresh, sliders). Returns the updated compact snapshot by default.",
            listOf("x1", "y1", "x2", "y2"),
            "x1" to prop("number", "Start x"), "y1" to prop("number", "Start y"),
            "x2" to prop("number", "End x"), "y2" to prop("number", "End y"),
            "frame_id" to prop("string", "Optional frame id from android_screenshot to verify the screen has not changed"),
            "image_coordinates" to prop("boolean", "When true with frame_id, treat coordinates as screenshot image pixels and auto-scale to display pixels"),
            "duration_ms" to prop("integer", "How long the swipe takes (default 300; longer = slower drag)")
        ))
        put(tool("android_drag", "Continuous multi-step pointer drag (down -> move -> up, or cancel) keeping one finger held across calls for drag-and-drop, map panning, or fine sliders.",
            listOf("phase"),
            "phase" to prop("string", "Drag phase", listOf("down", "move", "up", "cancel")),
            "gesture_id" to prop("integer", "Gesture id returned by down; required for move/up/cancel. Omit on down to auto-allocate."),
            "x" to prop("number", "Screen x in pixels (or image x when image_coordinates=true); required for down/move/up"),
            "y" to prop("number", "Screen y in pixels (or image y when image_coordinates=true); required for down/move/up"),
            "frame_id" to prop("string", "Optional frame id from android_screenshot to verify the screen has not changed"),
            "image_coordinates" to prop("boolean", "When true with frame_id, treat x/y as screenshot image pixels and auto-scale to display pixels")
        ))
        put(tool("android_global_action", "Send back on the selected display, or run main-screen navigation (home, recents, notifications, quick_settings, power_dialog, lock_screen, split_screen). Returns the updated compact snapshot by default.",
            listOf("action"),
            "action" to prop("string", "Action", listOf("back", "home", "recents", "notifications", "quick_settings", "power_dialog", "lock_screen", "split_screen"))
        ))
        put(tool("android_list_apps", "List installed launchable apps as label and package name.", emptyList(),
            "filter" to prop("string", "Match apps whose label or package contains this")
        ))
        put(tool("android_app_note",
            "Save, list, or delete reusable per-app operating notes (navigation paths, direct intents/URIs, recurring popups or input quirks). Saved notes appear automatically when opening that app.",
            listOf("action"),
            "action" to prop("string", "Operation", listOf("save", "list", "delete")),
            "package" to prop("string", "App package name, e.g. com.tencent.mm (defaults to current foreground app for save/delete; optional for list)"),
            "text" to prop("string", "Concise reusable path, intent URI, or quirk for save (semantic labels, not coordinates or element ids)"),
            "id" to prop("integer", "Note id for delete")
        ))
        put(tool("android_launch_app", "Open an app by package name or label on the selected display and return its compact snapshot by default.", emptyList(),
            "package" to prop("string", "Package name, e.g. com.android.settings"),
            "name" to prop("string", "App label as shown in the launcher, e.g. Settings")
        ))
        put(tool("android_open_intent", "Open a known link or settings action directly on the selected display and return its compact snapshot by default. Pass package to pin a handler.",
            emptyList(),
            "action" to prop("string", "Intent action (default android.intent.action.VIEW)"),
            "uri" to prop("string", "Data URI"),
            "package" to prop("string", "Open in this app")
        ))
        put(tool("android_wait_for", "Wait for text to appear or disappear on the selected display. Pass text for reliable waiting across displays (omit text only for main-screen idle).", emptyList(),
            "text" to prop("string", "Text or description to wait for"),
            "gone" to prop("boolean", "Wait for the text to disappear instead"),
            "timeout_ms" to prop("integer", "Give up after this long (default 5000, max 30000)")
        ))
        put(tool("android_press_key", "Press a key on the selected display, e.g. BACK, ENTER, DEL, TAB, or a key code. Returns the updated compact snapshot by default.",
            listOf("key"),
            "key" to prop("string", "Key name (KEYCODE_ prefix optional) or key code")
        ))
        put(tool("android_install_apk", "Install an APK via Shizuku or ADB (main display mode).", listOf("path"),
            "path" to prop("string", "APK path, absolute or relative to the terminal home")
        ))
        put(tool("android_uninstall_app", "Uninstall an app via Shizuku, ADB, or system dialog (main display mode).",
            listOf("package"),
            "package" to prop("string", "Package name"),
            "keep_data" to prop("boolean", "Keep the app's data and cache")
        ))
        put(tool("android_force_stop_app", "Force-stop an app via Shizuku or ADB (main display mode).", listOf("package"),
            "package" to prop("string", "Package name")
        ))
        put(tool("android_adb_shell", "Run an Android shell command on this phone (main display mode).",
            listOf("command"),
            "command" to prop("string", "Shell command"),
            "timeout_seconds" to prop("integer", "Default 30, max 60 via Shizuku or 300 via ADB")
        ))
    }
}
