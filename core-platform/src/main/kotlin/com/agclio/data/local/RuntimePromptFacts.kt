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


val RuntimeEnvironment.promptFacts: RuntimePromptFacts
    get() = when (this) {
        is RuntimeEnvironment.Native -> RuntimePromptFacts(
            displayName = "Android 原生环境",
            canReadAppFiles = true,
            executionNotes = "- Android app permissions, Bionic. Use TMPDIR ($temporaryPath).\n$LOCAL_DEVICE_TOOL_INSTRUCTIONS",
        )
        is RuntimeEnvironment.IndependentLinux -> RuntimePromptFacts(
            displayName = if (isRootExecutor) "独立 Linux (Root)" else "独立 Linux",
            canReadAppFiles = isRootExecutor,
            executionNotes = "- Linux (${distro.libc.name.lowercase()}). Use guest paths. Mapped projects: $projectsPath when configured." +
                "\n- Batch related short commands in the same working directory into one execution call when the tool supports it. Preserve each step's output and propagate failures." +
                "\n- Use separate calls when a result must guide the next action, a step needs approval, or the user requests separate calls." +
                "\n- Start long-running commands once. If the tool returns a session, use it to wait for completion and collect output." +
                (if (isRootExecutor)
                    "\n- Running as full root (uid=0) in native kernel chroot. Android host directories are mounted under `/mnt/android/` (`/mnt/android/sdcard`, `/mnt/android/data-adb`, `/mnt/android/data`, `/mnt/android/system`, `/mnt/android/vendor`, `/mnt/android/apex`)." +
                    "\n- Run Android host commands directly in PID 1's global mount namespace (e.g. `pm`, `am`, `settings`, `getprop`, `setprop`, `dumpsys`, `magisk`, `ksud`): `android-root PROGRAM [ARG ...]` or `android-root -c 'COMMAND'`."
                else "") +
                (if (com.agclio.data.adb.LinuxShizukuBridge.ready.value)
                    "\n- Authorized Android host commands: `shizuku PROGRAM [ARG ...]` or `shizuku -c 'COMMAND'`."
                else "") + "\n$LOCAL_DEVICE_TOOL_INSTRUCTIONS",
        )
        is RuntimeEnvironment.Termux -> RuntimePromptFacts(
            displayName = "Agclio 内置环境",
            canReadAppFiles = true,
            executionNotes = """
                - Android app user (Termux). Use TMPDIR ($temporaryPath), PREFIX, home $homePath and phone storage /sdcard.
                - Install with `pkg install <name>`. Ask before root access (su).
                $LOCAL_DEVICE_TOOL_INSTRUCTIONS
            """.trimIndent(),
        )
    }
