package ai.antigem.data.local

/**
 * Run both official App Server and official stdio Proxy in the existing Rust-owned
 * process tree. No detached daemon, updater, TCP listener or custom protocol.
 */
internal object CodexSharedTransport {
    fun supported(server: LocalCommandResult, proxy: LocalCommandResult, tui: LocalCommandResult): Boolean =
        server.exitCode == 0 && proxy.exitCode == 0 && tui.exitCode == 0 &&
            server.output.contains("--listen") && server.output.contains("unix://") &&
            proxy.output.contains("--sock") && tui.output.contains("--remote")

    fun socketPath(temp: String, id: String): String {
        require(temp.startsWith("/") && id.matches(Regex("[a-f0-9-]{36}")))
        val socket = temp.trimEnd('/') + "/agc-" + id.replace("-", "").take(16) + "/c.sock"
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

    fun argv(shell: String, executable: String, socket: String): List<String> =
        listOf(shell, "-c", SCRIPT, "agclio-codex", executable, socket)

    // Positional arguments keep all runtime paths out of shell source.
    // Stdout belongs exclusively to the official proxy's JSON-RPC stream.
    private val SCRIPT = """
        set -eu
        cli="${'$'}1"
        sock="${'$'}2"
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
        "${'$'}cli" app-server --listen "unix://${'$'}sock" </dev/null >&2 &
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
