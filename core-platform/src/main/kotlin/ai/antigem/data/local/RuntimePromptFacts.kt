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
            executionNotes = "- Independent Linux with ${capabilities.libc.name.lowercase()}. Paths are guest paths. A mapped workspace is available at $projectsPath when configured.",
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
        is RuntimeEnvironment.Ubuntu -> RuntimePromptFacts(
            displayName = "Ubuntu chroot",
            canReadAppFiles = false,
            executionNotes = if (install == null) {
                "- Ubuntu chroot is selected on this phone. Its environment has not been installed."
            } else {
                val os = install.os.takeIf { it.isNotBlank() } ?: "Ubuntu"
                val username = install.user
                """
                    - Android phone, inside a rooted Ubuntu chroot ($os), with glibc, apt, /tmp, /usr and /etc. It shares Android's kernel and lacks systemd. Start services yourself.
                    - You run as `$username` (home $homePath). Sudo gives root of the whole phone. Ask the user before using root access, including `sudo apt install <name>`.
                    - Phone storage is /sdcard and USB drives are under /storage when shared into the chroot. Changes to shared folders affect the phone's files.
                    - Android's own tools (`termux-*`, `am`, `pm`) are unavailable here.
                """.trimIndent()
            },
        )
    }
