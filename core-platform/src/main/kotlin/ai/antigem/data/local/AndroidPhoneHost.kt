package ai.antigem.data.local

import ai.antigem.data.automation.AndroidAutomation
import ai.antigem.data.automation.AutomationControl
import ai.antigem.data.preferences.AuthPreferences
import android.content.Context
import android.os.SystemClock
import android.util.Log
import org.json.JSONObject

/** Called only by the private Rust host channel. Scope is checked again after any approval. */
internal suspend fun executePhoneRequest(
    context: Context,
    session: RustLocalBridge.Session,
    request: JSONObject,
    current: () -> Boolean,
): RuntimeBridgeHooks.SessionHostReceipt {
    val start = SystemClock.elapsedRealtime()
    val runtime = request.getString("runtimeId")
    val intent = request.getJSONObject("intent")
    val generation = intent.getLong("generation")
    val binding = RustCodexRuntime.existingBinding(context, runtime)
    check(request.getString("provider") == "codex" && binding != null &&
        binding.session === session && binding.generation == generation &&
        binding.profile == request.getString("profile") && binding.sharedServerUrl == null)
    fun live() = current() && !AuthPreferences.currentRemoteMode &&
        RustCodexRuntime.isActiveBinding(context, binding) && AndroidAutomation.isServiceRunning()
    check(live()) { "Phone control unavailable" }
    if (request.isNull("conversationId")) {
        val tools = AndroidAutomation.tools()
        for (i in 0 until tools.length()) {
            val spec = tools.getJSONObject(i)
            if (spec.getString("name") == "android_get_ui_tree") {
                spec.put("description", spec.getString("description") + "\n" + AndroidAutomation.INSTRUCTIONS)
            }
        }
        return RuntimeBridgeHooks.SessionHostReceipt(JSONObject().put("runtimeId", binding.runtime.id).put("tools", tools))
    }

    val thread = request.getString("conversationId")
    val tool = intent.getString("tool")
    val turn = intent.getString("turnId")
    val owner = RuntimeBridgeHooks.ownsPhoneThread
    fun admitted() = live() && RuntimeBridgeHooks.ownsPhoneThread === owner && owner(thread, runtime, turn)
    check(admitted() && turn.isNotBlank()) { "Phone session changed" }
    val readScope = if (tool == "android_get_ui_tree" &&
        AutomationControl.status.value.mode == AutomationControl.Mode.AUTO) {
        val epoch = checkNotNull(AutomationControl.automaticUiReadGeneration(context)) { "Unlock the phone before reading" }
        val verify = { admitted() && AutomationControl.automaticUiReadGeneration(context) == epoch }
        verify
    } else null
    val result = AndroidAutomation.call(context, tool, intent.getJSONObject("args"), readScope, ::admitted)
    check(admitted()) { "Phone session changed during execution" }
    Log.d("AndroidPhoneHost", "hostMs=${SystemClock.elapsedRealtime() - start} error=${result.optBoolean("isError")}")
    // Keep room for the envelope under the private host channel’s 2 MiB receipt limit.
    val image = result.optJSONArray("content")?.optJSONObject(0)
    if (image?.optString("type") == "image" && image.optString("data").length > 1_900_000) {
        image.remove("data")
        image.remove("mimeType")
        image.put("type", "text").put("text", "Screenshot too large. Lower max_width or quality.")
        result.put("isError", true)
    }
    return RuntimeBridgeHooks.SessionHostReceipt(result.put("runtimeId", binding.runtime.id))
}
