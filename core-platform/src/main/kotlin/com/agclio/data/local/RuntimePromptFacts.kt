package com.agclio.data.local

data class RuntimePromptFacts(
    val displayName: String,
    val canReadAppFiles: Boolean,
    val executionNotes: String,
) {
    companion object {
        fun remote() = RuntimePromptFacts(
            displayName = "远程服务器",
            canReadAppFiles = false,
            executionNotes = """
                - Use server paths. Ask before root access (sudo/su).
            """.trimIndent(),
        )
    }
}

internal const val LOCAL_PHONE_UI_NOTE = "- For Android screen reading, tapping, scrolling, typing or opening apps, use the advertised phone UI tools (agclio_phone discovery or android_automation_mcp). The host selects the display. Shizuku, ADB and android-root execute host commands; never use them as a substitute for phone UI control. If the UI tool is unavailable, report the actual limitation."

internal const val LOCAL_BROWSER_NOTE = "- For interactive website navigation, use Agclio's advertised browser tools: agclio_browser_discover (discover then call), or web_preview_mcp / web_preview_navigate (including agclio_browser_ prefixes), then snapshot/act. dev_web_preview_* is only the matching live Run preview. AGY browserSubagent/chrome_devtools is not Agclio's browser; do not ask users to configure Chrome remote debugging or substitute phone UI. If unavailable, report the actual Agclio tool limitation."

val RuntimeEnvironment.promptFacts: RuntimePromptFacts
    get() = when (this) {
        is RuntimeEnvironment.Native -> RuntimePromptFacts(
            displayName = "Android 原生环境",
            canReadAppFiles = true,
            executionNotes = "- Android app permissions, Bionic. Use TMPDIR ($temporaryPath).\n$LOCAL_PHONE_UI_NOTE\n$LOCAL_BROWSER_NOTE",
        )
        is RuntimeEnvironment.IndependentLinux -> RuntimePromptFacts(
            displayName = if (isRootExecutor) "独立 Linux (Root)" else "独立 Linux",
            canReadAppFiles = isRootExecutor,
            executionNotes = "- Linux (${distro.libc.name.lowercase()}). Use guest paths. Mapped projects: $projectsPath when configured." +
                (if (isRootExecutor)
                    "\n- Running as full root (uid=0) in native kernel chroot. Android host directories are mounted under `/mnt/android/` (`/mnt/android/sdcard`, `/mnt/android/data-adb`, `/mnt/android/data`, `/mnt/android/system`, `/mnt/android/vendor`, `/mnt/android/apex`)." +
                    "\n- Run Android host commands directly in PID 1's global mount namespace (e.g. `pm`, `am`, `settings`, `getprop`, `setprop`, `dumpsys`, `magisk`, `ksud`): `android-root PROGRAM [ARG ...]` or `android-root -c 'COMMAND'`."
                else "") +
                (if (com.agclio.data.adb.LinuxShizukuBridge.ready.value)
                    "\n- Authorized Android host commands: `shizuku PROGRAM [ARG ...]` or `shizuku -c 'COMMAND'`."
                else "") + "\n$LOCAL_PHONE_UI_NOTE\n$LOCAL_BROWSER_NOTE",
        )
        is RuntimeEnvironment.Termux -> RuntimePromptFacts(
            displayName = "Agclio 内置环境",
            canReadAppFiles = true,
            executionNotes = """
                - Android app user (Termux). Use TMPDIR ($temporaryPath), PREFIX, home $homePath and phone storage /sdcard.
                - Install with `pkg install <name>`. Ask before root access (su).
                $LOCAL_PHONE_UI_NOTE
                $LOCAL_BROWSER_NOTE
            """.trimIndent(),
        )
    }
