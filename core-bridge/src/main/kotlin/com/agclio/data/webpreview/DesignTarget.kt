package com.agclio.data.webpreview

import com.agclio.data.session.SessionKey
import com.agclio.data.local.LocalServerManager
import com.agclio.data.local.RustPublicServices
import com.agclio.data.local.localSharedBridgeScope
import com.agclio.data.session.AgclioSessionClient
import java.net.URI

/** The exact native conversation and workspace, not whichever chat happens to be visible later. */
data class DesignTarget(val key:SessionKey,val runtimeId:String,val cwd:String,val bridgeEpoch:Long)
data class DesignHandoff(val target:DesignTarget,val text:String,val imagePath:String?=null)

/** Local renderer provenance, captured with the actual run, not derived from a typed URL or tab. */
class WebPreviewBinding private constructor(
    val target: DesignTarget,
    private val scope: String,
    private val generation: String,
) {
    val bridgeGeneration: String get() = generation

    fun isCurrent(): Boolean =
        LocalServerManager.rustHostConnection().generation == generation &&
            RustPublicServices.localSharedBridgeScope(AgclioSessionClient.CAPABILITY) == scope

    fun savedReceipt(): org.json.JSONObject = org.json.JSONObject()
        .put("profile", target.key.profile).put("provider", target.key.provider.name)
        .put("conversation", target.key.conversationId).put("runtime", target.runtimeId)
        .put("cwd", target.cwd).put("epoch", target.bridgeEpoch)
        .put("scope", scope).put("generation", generation)

    companion object {
        /** Preserve provenance across a UI restart; never rebind to another Bridge generation. */
        fun restoreReceipt(value: org.json.JSONObject): WebPreviewBinding? = runCatching {
            val target = DesignTarget(SessionKey(value.getString("profile"),
                com.agclio.data.session.ProviderId.valueOf(value.getString("provider")),
                value.getString("conversation")), value.getString("runtime"), value.getString("cwd"),
                value.getLong("epoch"))
            WebPreviewBinding(target, value.getString("scope"), value.getString("generation"))
        }.getOrNull()

        fun capture(target: DesignTarget): WebPreviewBinding? {
            val connection = LocalServerManager.rustHostConnection()
            val generation = connection.generation ?: return null
            val scope = RustPublicServices.localSharedBridgeScope(AgclioSessionClient.CAPABILITY) ?: return null
            return WebPreviewBinding(target, scope, generation).takeIf { it.isCurrent() }
        }
    }
}

class WebPreviewSource(
    val binding: WebPreviewBinding,
    val runId: String,
    url: String,
    private val isRunAlive: () -> Boolean,
) {
    private val origin = loopbackOrigin(url)

    fun matchesOrigin(url: String): Boolean = origin != null && origin == loopbackOrigin(url)

    fun permits(url: String): Boolean = matchesOrigin(url) && binding.isCurrent() && isRunAlive()

    private fun loopbackOrigin(raw: String): Triple<String, String, Int>? {
        val uri = runCatching { URI(raw) }.getOrNull() ?: return null
        val scheme = uri.scheme?.lowercase()?.takeIf { it == "http" || it == "https" } ?: return null
        val host = uri.host?.lowercase()?.takeIf { it in setOf("localhost", "127.0.0.1", "0.0.0.0", "::1", "[::1]") } ?: return null
        if (uri.rawUserInfo != null) return null
        val port = if (uri.port == -1) (if (scheme == "https") 443 else 80) else uri.port
        return Triple(scheme, host, port).takeIf { port in 1..65535 }
    }
}
