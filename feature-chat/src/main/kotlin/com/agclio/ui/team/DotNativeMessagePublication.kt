package com.agclio.ui.team

import com.agclio.data.agent.team.DotNativeAssistantMessage
import java.util.UUID

/** Message-store adapter only: no rendering, tool publication or turn scheduling. */
internal class DotNativeMessagePublication(
    private val roomId: String,
    private val memberId: String,
    private val prototype: TeamDotThreadItem.DotBubble,
    private val put: (TeamDotThreadItem.DotBubble, Boolean) -> Unit,
    private val remove: (String) -> Unit,
    private val now: () -> Long = System::currentTimeMillis,
    private val onPublicMessageCompleted: (TeamDotThreadItem.DotBubble) -> Unit = {},
) {
    private val items = linkedMapOf<String, TeamDotThreadItem.DotBubble>()
    private var finalId: String? = null

    private fun stableId(item: DotNativeAssistantMessage): String {
        val scope = listOf(roomId, memberId, item.profile, item.provider, item.sessionId, item.turnId, item.itemId)
            .joinToString("") { "${it.length}:$it" }
        return "dot-native-${UUID.nameUUIDFromBytes(scope.toByteArray(Charsets.UTF_8))}"
    }

    fun observe(item: DotNativeAssistantMessage, visible: String): TeamDotThreadItem.DotBubble? {
        val id = stableId(item)
        if (item.withdrawn) {
            if (items[id]?.groupStatus == GroupBubbleStatus.STREAMING) {
                items.remove(id)
                remove(id)
                if (finalId == id) finalId = null
            }
            return null
        }
        if (item.terminalReply) finalId = id
        if (visible.isBlank()) return null
        val existing = items[id]
        val bubble = prototype.copy(id = id, stableKey = id, text = visible,
            timestampMs = existing?.timestampMs ?: now(),
            groupStatus = if (item.streaming) GroupBubbleStatus.STREAMING else GroupBubbleStatus.COMPLETED)
        if (existing == bubble) return null
        items[id] = bubble
        put(bubble, !item.streaming)
        // terminalReply is assigned with the turn receipt; false alone cannot prove
        // this is a public progress message rather than an unsettled final candidate.
        if (item.publicIntermediate && !item.streaming && !item.terminalReply && existing?.groupStatus != GroupBubbleStatus.COMPLETED) {
            onPublicMessageCompleted(bubble)
        }
        return bubble.takeIf { !item.streaming && !item.terminalReply }
    }

    fun finalize(base: TeamDotThreadItem.DotBubble): TeamDotThreadItem.DotBubble =
        finalId?.let { items[it] }?.let { base.copy(id = it.id, stableKey = it.stableKey, timestampMs = it.timestampMs) } ?: base

    fun hasItems(): Boolean = items.isNotEmpty()

    fun discardFinal() {
        finalId?.let { id -> if (items.remove(id) != null) remove(id) }
        finalId = null
    }

    fun preserveInterrupted() {
        items.values.filter { it.groupStatus == GroupBubbleStatus.STREAMING }.forEach {
            val stopped = it.copy(groupStatus = GroupBubbleStatus.ABORTED)
            items[it.id] = stopped
            put(stopped, true)
        }
    }
}
