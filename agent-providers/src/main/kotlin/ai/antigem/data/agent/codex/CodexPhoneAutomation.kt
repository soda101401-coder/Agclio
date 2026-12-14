package ai.antigem.data.agent.codex

import ai.antigem.data.automation.AndroidAutomation
import ai.antigem.data.preferences.AuthPreferences
import ai.antigem.data.remote.AndroidLocalBridgeServer
import android.provider.Settings
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

/** Explicit user action for the local Codex settings target only. */
suspend fun CodexChatBackend.connectPhoneAutomation(): Int {
    val target = mcpSettingsTarget()
    check(!AuthPreferences.isRemoteEndpoint() && !target.startsWith("remote:"))
    check(AndroidAutomation.isServiceRunning())
    val bridge = AndroidLocalBridgeServer.instance
    bridge.start(application)
    val port = checkNotNull(withTimeoutOrNull(3000) {
        while (bridge.listeningPort() == null) delay(50)
        bridge.listeningPort()
    }) { "Android MCP offline" }
    val id = Settings.Secure.getString(application.contentResolver, Settings.Secure.ANDROID_ID)
    check(!id.isNullOrBlank())
    val name = AndroidLocalBridgeServer.ANDROID_AUTOMATION_MCP_NAME
    val value = buildJsonObject {
        put("url", "http://127.0.0.1:$port/android")
        putJsonObject("http_headers") { put("X-Device-Id", id) }
        put("enabled", true)
    }
    writeMcp(name, value, target, null, phonePreset = true).getOrThrow()
    repeat(3) { attempt ->
        if (attempt > 0) delay(800)
        val live = mcpList(expectedTarget = target).getOrThrow().firstOrNull { it.name == name }
        if (live?.status == "connected" && live.toolCount > 0 &&
            live.config["url"] == value["url"] && live.config["enabled"] != JsonPrimitive(false)) return live.toolCount
    }
    return 0
}
