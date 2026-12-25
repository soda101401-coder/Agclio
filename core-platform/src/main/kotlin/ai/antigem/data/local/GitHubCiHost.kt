package ai.antigem.data.local

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** Fixed read-only GitHub CLI capability using the selected runtime's existing account. */
object GitHubCiHost {
    private val segment = Regex("[A-Za-z0-9_.-]{1,100}")
    private fun validSegment(value: String) = segment.matches(value) && value != "." && value != ".."
    private fun id(value: String) = value.all { it in '0'..'9' } && value.toLongOrNull()?.let { it > 0 } == true
    internal fun allowedEndpoint(endpoint: String, logs: Boolean): Boolean {
        val parts = endpoint.split('/')
        if (parts.size < 5 || parts[0] != "repos" || !validSegment(parts[1]) || !validSegment(parts[2])) return false
        return when {
            parts.size == 5 && !logs && parts[3] in setOf("pulls", "check-runs") -> id(parts[4])
            parts.size == 6 && !logs && parts[3] == "commits" &&
                parts[4].matches(Regex("[0-9a-fA-F]{40}")) ->
                parts[5].matches(Regex("check-runs\\?per_page=20&page=[1-3]&filter=latest"))
            parts.size == 6 && !logs && parts[3] == "actions" && parts[4] == "jobs" -> id(parts[5])
            parts.size == 7 && logs && parts[3] == "actions" && parts[4] == "jobs" && parts[6] == "logs" -> id(parts[5])
            else -> false
        }
    }

    internal fun readEnvironment(configDir: String) = mapOf(
        "GH_CONFIG_DIR" to configDir,
        // Explicitly use the chosen profile's existing on-disk gh account;
        // ambient token overrides must not silently select another account.
        "GH_TOKEN" to "", "GITHUB_TOKEN" to "",
        "GH_ENTERPRISE_TOKEN" to "", "GITHUB_ENTERPRISE_TOKEN" to "",
        "GH_PROMPT_DISABLED" to "1", "GH_NO_UPDATE_NOTIFIER" to "1",
        "GH_SPINNER_DISABLED" to "1", "GH_PAGER" to "cat", "GH_DEBUG" to "",
        "NO_COLOR" to "1", "BROWSER" to "true"
    )

    suspend fun read(context: Context, runtime: RuntimeEnvironment, profile: String,
        intent: JSONObject, stillCurrent: () -> Boolean): JSONObject = RuntimeEnvironments.withUse(runtime) {
        withContext(Dispatchers.IO) {
            val endpoint = intent.getString("endpoint")
            val logs = intent.getBoolean("logs")
            require(allowedEndpoint(endpoint, logs)) { "Invalid GitHub read endpoint" }
            check(runtime.isInstalled && runtime.supportsStdio && stillCurrent()) { "GitHub execution scope changed" }
            check(RuntimeEnvironments.current(context).identity == runtime.identity) { "GitHub runtime changed" }
            // Match GitHubManager's existing gh home and credential resolver;
            // don't export the token or create another account/config store.
            AgentPersistentStorage.ensureMigrated(context, runtime, profile = profile)
            // The Linux launch must mount this exact profile even if UI
            // switches after current() but before the process is admitted.
            // Termux is a terminal-only runtime (supportsStdio=false); native
            // Android uses the same explicitly pinned host directory.
            val pinned = profile.takeIf { runtime is RuntimeEnvironment.IndependentLinux }
            val environment = readEnvironment(AgentPersistentStorage.guestGhConfigDir(context, runtime, profile))
            val gh = runtime.resolveExecutable("gh", runtime.homePath, environment)
            check(stillCurrent()) { "GitHub execution scope changed" }
            val result = runtime.executeArgv(
                listOf(gh, "api", "--hostname", "github.com", "--method", "GET",
                    "--header", "Accept: application/vnd.github+json",
                    "--header", "X-GitHub-Api-Version: 2022-11-28", endpoint),
                timeoutSeconds = 30, workingDir = runtime.homePath, environment = environment, storageProfile = pinned,
                maxOutputBytes = if (logs) 128 * 1024 else 256 * 1024
            )
            check(stillCurrent() && RuntimeEnvironments.current(context).identity == runtime.identity) {
                "GitHub execution scope changed"
            }
            // Never expose failed gh stderr/diagnostic bodies (potential secrets).
            JSONObject().put("exitCode", result.exitCode).put("output", if (result.exitCode == 0) result.output else "")
        }
    }
}
