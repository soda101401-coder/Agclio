package com.agclio.data.local

import android.content.Context
import org.json.JSONObject

/** Routes Dot's public room choices through the existing owned local Team Control host. */
suspend fun RustPublicServices.planTeamGroupChat(context: Context, request: JSONObject): JSONObject? =
    teamControlPostImpl(context, "/api/local/team/control/rooms/chat-routing", request)
        ?.takeIf { it.optBoolean("ok", false) }
        ?.optJSONObject("plan")

/** Projects the selected room's public bubbles in the existing owned local Team Control host. */
suspend fun RustPublicServices.projectTeamDotContext(context: Context, request: JSONObject): JSONObject? =
    teamControlPostImpl(context, "/api/local/team/control/rooms/chat-context", request)
        ?.takeIf { it.optBoolean("ok", false) }
        ?.optJSONObject("context")

/** Explicit group send starts the same host used by native routing; the queue claim waits for the journal receipt. */
suspend fun RustPublicServices.startTeamDispatchHost(context: Context) {
    if (!com.agclio.data.preferences.AuthPreferences.isRemoteEndpoint() && LocalServerManager.rustHostAvailable(context)) {
        LocalServerManager.ensureRustHost(context.applicationContext)
    }
}
