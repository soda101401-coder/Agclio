package com.agclio.data.agent.dsh

import com.agclio.data.agent.team.NativeTeamRuntime
import com.agclio.data.agent.team.TeamSessionNode
import com.agclio.domain.model.Conversation
import android.app.Application
import java.util.concurrent.ConcurrentHashMap

/** DSH-native local team enrollment, per-session MCP registration, and message delivery. */
class DshLocalTeam internal constructor(private val dsh: DshChatBackend) {
    private val app: Application? get() = dsh.service.context.applicationContext as? Application
    private val runtime: NativeTeamRuntime? get() = app?.let(NativeTeamRuntime::get)

    val sessions get() = runtime?.sessions
    fun receiptScope(conversation: Conversation) = runtime?.receiptScope(conversation)
    fun receiptBelongsTo(node: TeamSessionNode, scope: String?) = runtime?.receiptBelongsTo(node, scope) == true
    val statusFeedReady get() = runtime?.statusFeedReady

    suspend fun cancelChild(rootId: String, childId: String): Boolean =
        runtime?.cancelChild(rootId, childId) ?: false

    private val registeredRoots = ConcurrentHashMap<String, NativeTeamRuntime.Enrollment>()

    internal suspend fun onDisconnect() {
        val registrations = registeredRoots.entries.filter { (id, enrollment) ->
            registeredRoots.remove(id, enrollment)
        }
        val teamRuntime = runtime
        for ((id, enrollment) in registrations) teamRuntime?.stopRoot(id, enrollment)
    }
}
