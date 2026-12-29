package com.agclio.data.local

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import org.json.JSONObject

/** Supervised native process receipts only. Rust interprets status and optional version. */
internal suspend fun observeClaudeAuthStatus(
    executable: String,
    includeVersion: Boolean,
    run: suspend (List<String>, Long) -> LocalCommandResult,
): JSONObject = coroutineScope {
    val version = if (includeVersion) async {
        try {
            val result = run(listOf(executable, "--version"), 15)
            if (result.output.toByteArray(Charsets.UTF_8).size > 32 * 1024) {
                "versionError" to "Native version output exceeded the observation budget."
            } else "versionResult" to JSONObject().put("exitCode", result.exitCode).put("output", result.output)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            "versionError" to "Claude version probe failed (${failure.javaClass.simpleName})."
        }
    } else null

    val auth = run(listOf(executable, "auth", "status"), 20)
    JSONObject().put("installed", true).put("bin_path", executable)
        .put("authResult", JSONObject().put("exitCode", auth.exitCode).put("output", auth.output)).apply {
            version?.await()?.let { (key, value) -> put(key, value) }
        }
}
