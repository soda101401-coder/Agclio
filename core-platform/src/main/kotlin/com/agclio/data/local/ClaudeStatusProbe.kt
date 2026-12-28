package com.agclio.data.local

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import org.json.JSONObject

/** Native authentication is authoritative; version is only optional display metadata. */
internal suspend fun readClaudeAuthStatus(
    executable: String,
    includeVersion: Boolean,
    run: suspend (List<String>, Long) -> LocalCommandResult,
): JSONObject = coroutineScope {
    val version = if (includeVersion) async {
        try {
            val result = run(listOf(executable, "--version"), 15)
            val text = result.output.trim()
            when {
                result.exitCode != 0 -> "version_error" to "Claude version probe exited ${result.exitCode}."
                text.isEmpty() || text.toByteArray(Charsets.UTF_8).size > 512 ->
                    "version_error" to "Invalid Claude version output."
                else -> "version" to text
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            "version_error" to "Claude version probe failed (${failure.javaClass.simpleName})."
        }
    } else null

    val auth = run(listOf(executable, "auth", "status"), 20)
    check(auth.exitCode in setOf(0, 1)) { "Claude authentication status failed." }
    JSONObject().put("success", true).put("installed", true).put("bin_path", executable)
        .put("auth", JSONObject(auth.output)).apply {
            version?.await()?.let { (key, value) -> put(key, value) }
        }
}
