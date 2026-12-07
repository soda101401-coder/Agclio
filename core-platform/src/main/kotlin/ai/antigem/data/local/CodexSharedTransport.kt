package ai.antigem.data.local

/**
 * Run both official App Server and official stdio Proxy in the existing Rust-owned
 * process tree. No detached daemon, updater, TCP listener or custom protocol.
 */
internal object CodexSharedTransport {
    // The token has the same byte length as the native execution ID prefix.
    // The environment adapter only needs to check the translated path length.
    fun socketTemplate(temp: String): String {
        val socket = temp.trimEnd('/') + "/agc-__AGC_SOCKET_ID_/c.sock"
        requireSocketPath(socket)
        return socket
    }

    /** Linux sockaddr_un.sun_path has 108 bytes including the terminating NUL.
     * PRoot may shorten a translated bind path using a process-private binding;
     * that binding cannot be assumed visible to another independently launched TUI. */
    fun requireSocketPath(path: String) {
        require(path.startsWith("/") && '\u0000' !in path &&
            path.toByteArray(Charsets.UTF_8).size < 108) {
            "Codex Unix socket path exceeds the portable limit."
        }
    }

    // Android's app UID is the outer boundary. Avoid the incompatible nested Codex
    // Linux sandbox by default for the managed local server only. Explicit native
    // permission selections, legacy user sandbox settings and managed requirements
    // remain authoritative; do not override approval_policy or write config.toml.
    private val localDefaults = listOf("-c", "default_permissions=\":danger-full-access\"")

    fun localAppServerArgv(executable: String, disableSandbox: Boolean = true): List<String> =
        if (disableSandbox) listOf(executable) + localDefaults + "app-server"
        else listOf(executable, "app-server")

    fun argv(shell: String, executable: String, socket: String, disableSandbox: Boolean = true): List<String> =
        if (disableSandbox) listOf(shell, "-c", SCRIPT, "agclio-codex", executable, socket) + localDefaults
        else listOf(shell, "-c", SCRIPT, "agclio-codex", executable, socket)

    // Positional arguments keep all runtime paths out of shell source.
    // Stdout belongs exclusively to the official proxy's JSON-RPC stream.
    private val SCRIPT = """
        set -eu
        cli="${'$'}1"
        sock="${'$'}2"
        shift 2
        dir="${'$'}{sock%/*}"
        umask 077
        mkdir -m 700 "${'$'}dir"
        server=""
        cleanup() {
            if [ -n "${'$'}server" ]; then
                kill "${'$'}server" 2>/dev/null || :
                wait "${'$'}server" 2>/dev/null || :
            fi
            rm -f "${'$'}sock"
            rmdir "${'$'}dir" 2>/dev/null || :
        }
        trap cleanup EXIT
        trap 'exit 143' TERM
        trap 'exit 130' INT
        trap 'exit 129' HUP
        "${'$'}cli" "${'$'}@" app-server --listen "unix://${'$'}sock" </dev/null >&2 &
        server=${'$'}!
        i=0
        while [ ! -S "${'$'}sock" ]; do
            if ! kill -0 "${'$'}server" 2>/dev/null || [ "${'$'}i" -ge 15 ]; then
                echo "Codex shared server failed to open socket" >&2
                exit 1
            fi
            i=${'$'}((i + 1))
            sleep 1
        done
        "${'$'}cli" app-server proxy --sock "${'$'}sock"
    """.trimIndent()
}
