package com.agclio.data.local

/** The same local discovery contract for developer and DOT Work conversations.
 * These are discovery directions, never a claim that an app tool is connected. */
const val LOCAL_DEVICE_TOOL_INSTRUCTIONS = "- For phone UI, look for the advertised agclio_phone discovery/call or advertised android_* UI tools (names may have native prefixes). The host selects the display. Never substitute Shizuku/ADB/android-root; if discovery or execution is unavailable, report the actual limitation.\n" +
    "- For interactive web browsing, look for agclio_browser_discover (discover then call), or advertised web_preview_* tools (possibly agclio_browser_ prefixed). dev_web_preview_* is only the owned Run renderer. Never substitute phone UI or AGY browserSubagent/chrome_devtools. If unavailable, report the actual Agclio browser limitation; do not ask for Chrome remote debugging."
