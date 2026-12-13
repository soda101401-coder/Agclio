package ai.antigem.data.local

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
            executionNotes = "- Android app permissions, Bionic. Use TMPDIR ($temporaryPath).",
        )
        is RuntimeEnvironment.IndependentLinux -> RuntimePromptFacts(
            displayName = "独立 Linux",
            canReadAppFiles = false,
            executionNotes = "- Linux (${distro.libc.name.lowercase()}). Use guest paths. Mapped projects: $projectsPath when configured." +
                if (ai.antigem.data.adb.LinuxShizukuBridge.ready.value)
                    "\n- Authorized Android host shell: `shizuku PROGRAM [ARG ...]` or `shizuku -c 'COMMAND'`."
                else "",
        )
        is RuntimeEnvironment.Termux -> RuntimePromptFacts(
            displayName = "Agclio 内置环境",
            canReadAppFiles = true,
            executionNotes = """
                - Android app user (Termux). Use TMPDIR ($temporaryPath), PREFIX, home $homePath and phone storage /sdcard.
                - Install with `pkg install <name>`. Ask before root access (su).
            """.trimIndent(),
        )
    }
