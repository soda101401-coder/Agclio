package com.agclio.ui.components

import android.content.Context
import android.view.ViewGroup
import com.agclio.data.local.RuntimeBridgeHooks.BrowserSessionOwner
import com.agclio.data.webpreview.OwnedWebPreviewRegistry
import com.agclio.data.webpreview.WebPreviewMcp
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/** Actual native browser sessions live independently of which conversation or Run page is visible. */
object NativeBrowserSessions {
    private data class Mount(val context: Context, val root: ViewGroup)
    private var mount: Mount? = null
    private val registry = OwnedWebPreviewRegistry(
        createHost = { owner, session ->
            mount?.let { BackgroundWebPreviewHost(it.context, it.root, session, storageName(owner)) }
        },
        retireHost = { host: BackgroundWebPreviewHost -> host.destroy() },
    )
    val entries = registry.entries

    fun attachActivity(context: Context, root: ViewGroup) {
        val previous = mount
        if (previous?.root === root) return
        if (previous != null) detachActivity(previous.root)
        mount = Mount(context, root)
        entries.value.forEach { it.host.attachActivity(context, root) }
    }

    fun detachActivity(root: ViewGroup) {
        if (mount?.root !== root) return
        entries.value.forEach { it.host.detachActivity(root) }
        mount = null
    }

    suspend fun retireBridge(generation: String) = withContext(Dispatchers.Main.immediate) {
        registry.retireBridge(generation)
    }

    suspend fun execute(owner: BrowserSessionOwner, turnId: String, tool: String, args: JSONObject): JSONObject {
        // Scope and active turn authority were established by the private Rust socket;
        // neither UI selection nor another room's renderer participates in this route.
        if (turnId.isBlank()) return unavailable("Browser turn owner is unavailable.")
        val entry = withContext(Dispatchers.Main.immediate) { registry.resolve(owner) }
            ?: return unavailable("The Android browser renderer is not mounted.")
        val result = WebPreviewMcp.callSessionTool(entry.session, tool, args)
        // A newer native generation may have retired the old renderer during a suspended call.
        return if (entries.value.any { it === entry }) result
        else unavailable("Browser owner changed; operation outcome is unconfirmed. Stop and do not replay.")
    }

    private fun unavailable(message: String): JSONObject = JSONObject().put("isError", true)
        .put("content", JSONArray().put(JSONObject().put("type", "text").put("text", message)))

    // Storage remains private to the same logical native session across its runtime generations.
    private fun storageName(owner: BrowserSessionOwner): String {
        val hash = MessageDigest.getInstance("SHA-256")
        for (part in listOf(owner.profile, owner.provider, owner.runtimeId, owner.conversationId)) {
            val bytes = part.encodeToByteArray()
            hash.update("${bytes.size}:".encodeToByteArray())
            hash.update(bytes)
        }
        return "agclio-browser-${hash.digest().toHexString()}"
    }
}
