package com.agclio.data.github

/** Query native Git/gh once; no external text-filter utilities needed. */
internal object GitHubStatusProbe {
    fun command(host: String): String = """
        if command -v git >/dev/null 2>&1; then echo "@@GIT 1"; else echo "@@GIT 0"; fi
        printf '@@GITNAME %s\n' "${'$'}(git config --global user.name 2>/dev/null)"
        printf '@@GITEMAIL %s\n' "${'$'}(git config --global user.email 2>/dev/null)"
        helper=${'$'}(git config --global --get-all credential.https://github.com.helper 2>/dev/null)
        case "${'$'}helper" in
            *'auth git-credential'*) echo "@@HELPER 1" ;;
            *) echo "@@HELPER 0" ;;
        esac
        command -v gh >/dev/null 2>&1 || { echo "@@NOGH"; exit 0; }
        if version=${'$'}(gh --version 2>&1); then
            newline=${'$'}(printf '\n.')
            newline=${'$'}{newline%.}
            printf '@@VER %s\n' "${'$'}{version%%"${'$'}newline"*}"
        else
            printf '%s\n' "${'$'}version" >&2
            exit 1
        fi
        if gh auth token -h $host >/dev/null 2>&1; then echo "@@AUTH 1"; else echo "@@AUTH 0"; fi
        printf '@@STATUS %s\n' "${'$'}(gh auth status -h $host --json hosts 2>/dev/null)"
    """.trimIndent()

    fun field(output: String, tag: String): String? = output.lineSequence()
        .takeWhile { it != "@@STATUS" && !it.startsWith("@@STATUS ") }
        .firstOrNull { it == "@@$tag" || it.startsWith("@@$tag ") }
        ?.removePrefix("@@$tag")?.trim()

    // Status is the final field. Preserve native JSON even when pretty-printed;
    // JSON parsing, not tr or an assumed single line, defines its contents.
    fun authStatusJson(output: String): String = output.lineSequence()
        .dropWhile { it != "@@STATUS" && !it.startsWith("@@STATUS ") }
        .joinToString("\n").removePrefix("@@STATUS").trim()
}
