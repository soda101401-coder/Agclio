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
                - On the user's own server. The user reads and answers in the Agclio app on their phone. Paths are paths on the server.
                - Root: never use `sudo`, `su` or any other root access on your own. Ask the user first.
            """.trimIndent(),
        )
    }
}

val RuntimeEnvironment.promptFacts: RuntimePromptFacts
    get() = when (this) {
        is RuntimeEnvironment.Native -> RuntimePromptFacts(
            displayName = "Android 原生环境",
            canReadAppFiles = true,
            executionNotes = "- Android with Bionic. Use TMPDIR ($temporaryPath) for temporary files. The app runs with its own Android permissions.",
        )
        is RuntimeEnvironment.IndependentLinux -> RuntimePromptFacts(
            displayName = "独立 Linux",
            canReadAppFiles = false,
            executionNotes = "- Independent Linux with ${distro.libc.name.lowercase()}. Paths are guest paths. A mapped workspace is available at $projectsPath when configured." +
                if (ai.antigem.data.adb.LinuxShizukuBridge.ready.value)
                    "\n- For authorized local Android shell commands use `shizuku PROGRAM [ARG ...]` or `shizuku -c 'COMMAND'`. This runs on the phone as Android shell, outside the guest. No ADB connection required."
                else "",
        )
        is RuntimeEnvironment.Termux -> RuntimePromptFacts(
            displayName = "Agclio 内置环境",
            canReadAppFiles = true,
            executionNotes = """
                - Android, in Agclio's built-in Linux environment (Termux packages), as the app's own user. There is no sudo; /tmp, /usr and /etc are not usable.
                - Temporary files: use TMPDIR ($temporaryPath), never /tmp. Install packages with `pkg install <name>`.
                - Home is $homePath; phone storage is /sdcard.
                - Root: the phone may provide `su`. Ask the user before using any root access.
            """.trimIndent(),
        )
    }
