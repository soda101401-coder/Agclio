package com.agclio.data.remote

import android.app.Application
import com.agclio.data.agent.claude.ClaudePreferences
import com.agclio.data.local.LocalServerManager
import com.agclio.data.service.AgclioService
import com.agclio.data.preferences.AuthPreferences
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.json.JSONObject

/** The Android app owns device wake/permission, not any Agent session or UI focus. */
class AppExternalMcpAgentBridge(private val application: Application) : ExternalMcpAgentBridge {
    override fun call(operation: String, args: JsonObject, authorized: () -> Boolean): JsonObject =
        runBlocking(Dispatchers.IO) {
            check(authorized() && !AuthPreferences.isRemoteEndpoint()) { "Local MCP scope unavailable" }
            if (operation == "run_agent" && !AgclioService.isRunning) {
                // Android may disallow a new foreground service when backgrounded;
                // an already-live :runtime owner remains usable without starting UI.
                runCatching { AgclioService.start(application) }
            }
            // The last chosen new-chat provider is a UI preference, not an execution owner.
            val preferred = ClaudePreferences(application).newChatAgent.value.name.lowercase(java.util.Locale.ROOT)
            val payload = JSONObject().put("operation", operation).put("args", JSONObject(args.toString()))
                .put("defaultProvider", preferred)
            val result = LocalServerManager.externalMcp(application, payload, authorized)
            Json.parseToJsonElement(result.toString()).jsonObject
        }
}
