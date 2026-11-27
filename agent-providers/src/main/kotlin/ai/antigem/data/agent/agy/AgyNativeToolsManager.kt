package ai.antigem.data.agent.agy

import android.content.Context
import ai.antigem.data.local.RuntimeEnvironment
import ai.antigem.data.local.RuntimeEnvironments
import ai.antigem.data.preferences.AuthPreferences
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * A deliberately bounded subset of Google's documented native tool names.
 * A missing name is not proof that the installed CLI lacks that capability.
 */
enum class AgyNativeTool(val nativeName: String) {
    READ("view_file"),
    SEARCH("grep_search"),
    FIND("find_by_name"),
    EDIT("replace_file_content"),
    SHELL("run_command")
}

data class AgyToolProfile(
    val tools: Set<AgyNativeTool> = emptySet(),
    val inheritMcp: Boolean = false,
    val inheritCustomizations: Boolean = false
) {
    fun render(): String = buildString {
        appendLine("---")
        appendLine("name: " + NAME)
        appendLine("description: Agclio managed native tool profile")
        appendLine("mainAgent: true")
        appendLine("subagent: false")
        appendLine("model: inherit")
        appendLine("commandExecutionPolicy: " + if (AgyNativeTool.SHELL in tools) "sandbox" else "off")
        appendLine("inheritMcp: " + inheritMcp)
        appendLine("inheritCustomizations: " + inheritCustomizations)
        // Explicit nonempty allowlist: the documented always-present message tool.
        // Do not depend on a potentially version-specific interpretation of tools: [].
        appendLine("tools:")
        appendLine("  - send_message")
        AgyNativeTool.entries.filter { it in tools }.forEach { appendLine("  - " + it.nativeName) }
        appendLine("---")
        appendLine("Respond to the user using the available capabilities.")
    }

    companion object {
        const val NAME = "agclio-native-tools"
        const val RELATIVE_PATH = ".gemini/config/agents/agclio-native-tools.md"

        /** Only exact files produced by this editor are editable; do not rewrite user YAML. */
        internal fun parseManaged(source: String): AgyToolProfile? {
            val normalized = source.trimEnd('\n', '\r')
            val lines = normalized.lines()
            val profile = AgyToolProfile(
                tools = AgyNativeTool.entries.filter { "  - " + it.nativeName in lines }.toSet(),
                inheritMcp = "inheritMcp: true" in lines,
                inheritCustomizations = "inheritCustomizations: true" in lines
            )
            return profile.takeIf { it.render().trimEnd('\n', '\r') == normalized }
        }
    }
}

data class AgyNativeToolStatus(
    val runtimeId: String,
    val profile: AgyToolProfile?,
    val path: String,
    val discovered: Boolean,
    val nativeAgents: String
)

/** Use the selected runtime and the CLI's actual discovery command; never change the global agent. */
class AgyNativeToolsManager(context: Context) {
    private val app = context.applicationContext

    private fun runtime(): RuntimeEnvironment {
        check(!AuthPreferences.isRemoteEndpoint()) { "Local AGY runtime required" }
        return RuntimeEnvironments.current(app).also { check(it.isInstalled) { "Runtime not installed" } }
    }

    private fun quote(value: String) = "'" + value.replace("'", "'\\''") + "'"

    private suspend fun run(runtime: RuntimeEnvironment, command: String): String {
        val result = runtime.executeCommand(command, timeoutSeconds = 30, workingDir = runtime.homePath)
        check(result.exitCode == 0) { "AGY native tool operation failed" }
        return result.output
    }

    private fun path(runtime: RuntimeEnvironment) = runtime.homePath.trimEnd('/') + "/" + AgyToolProfile.RELATIVE_PATH

    private suspend fun readProfile(runtime: RuntimeEnvironment): AgyToolProfile? {
        val file = quote(path(runtime))
        val result = run(runtime, "if [ -L " + file + " ]; then exit 4; elif [ -f " + file +
            " ]; then printf '%s\\n' AGCLIO_PRESENT; cat " + file +
            "; elif [ -e " + file + " ]; then exit 4; else printf '%s\\n' AGCLIO_ABSENT; fi")
        if (result.trim() == "AGCLIO_ABSENT") return null
        check(result.startsWith("AGCLIO_PRESENT\n")) { "Cannot read AGY profile" }
        return AgyToolProfile.parseManaged(result.substringAfter('\n'))
            ?: error("An existing AGY agent definition is not managed by this editor")
    }

    private suspend fun status(runtime: RuntimeEnvironment): AgyNativeToolStatus {
        val executable = runtime.resolveExecutable("agy", runtime.homePath, emptyMap())
        val help = run(runtime, quote(executable) + " --help")
        check(Regex("(^|\\s)--agent(\\s|=|,|$)").containsMatchIn(help)) { "Installed AGY does not advertise --agent" }
        val listing = run(runtime, quote(executable) + " agents")
        val profile = readProfile(runtime)
        val discovered = profile != null && Regex("(?<![A-Za-z0-9_-])" + AgyToolProfile.NAME +
            "(?![A-Za-z0-9_-])").containsMatchIn(listing)
        return AgyNativeToolStatus(runtime.id, profile, path(runtime), discovered, listing.take(12000))
    }

    suspend fun inspect(): AgyNativeToolStatus = withContext(Dispatchers.IO) {
        mutex.withLock { status(runtime()) }
    }

    suspend fun save(expected: AgyNativeToolStatus, profile: AgyToolProfile): AgyNativeToolStatus =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                val runtime = runtime()
                check(runtime.id == expected.runtimeId) { "Runtime changed; refresh first" }
                val current = status(runtime)
                check(current.profile == expected.profile) { "AGY profile changed; refresh first" }
                val target = quote(current.path)
                val parent = quote(current.path.substringBeforeLast('/'))
                // Same-directory staging with restrictive mode, compare-before-replace.
                // Never replace an unknown profile or follow a target symlink.
                val prior = expected.profile?.render()
                val condition = if (prior == null) {
                    "test ! -e " + target + " && test ! -L " + target
                } else {
                    "test ! -L " + target + " && test -f " + target +
                        " && printf '%s' " + quote(prior) + " | cmp -s - " + target
                }
                val publish = if (prior == null) "ln \"\$stage\" " + target
                    else "mv -f \"\$stage\" " + target
                val command = "umask 077; mkdir -p " + parent + " || exit 1; " +
                    "stage=\$(mktemp " + parent + "/.agclio-tools.XXXXXX) || exit 1; " +
                    "trap 'rm -f \"\$stage\"' EXIT; " +
                    "printf '%s' " + quote(profile.render()) + " > \"\$stage\" || exit 1; " +
                    "( " + condition + " ) || exit 4; " + publish
                run(runtime, command)
                val actual = status(runtime)
                check(actual.profile == profile) { "AGY profile write not verified" }
                // A saved file is separate from native recognition and active session selection.
                actual
            }
        }

    private companion object { val mutex = Mutex() }
}
