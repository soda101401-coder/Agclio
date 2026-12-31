package com.agclio.ui.team

import com.agclio.data.agent.team.DotNativeAssistantMessage

/**
 * Spoken progress cannot be withdrawn like a chat bubble. Consume only sealed
 * native items explicitly marked public, and leave unknown/speculative text to
 * the existing confirmed terminal reply. One instance belongs to one voice turn.
 */
internal class DotVoiceReplyProjection(private val profile: String) {
    private var sessionId: String? = null
    private var turnId: String? = null
    private var provider: String? = null
    private val spoken = linkedMapOf<String, String>()
    private var terminal: Pair<String, String>? = null

    fun bindSession(id: String) {
        if (sessionId == null) sessionId = id
    }

    fun observe(item: DotNativeAssistantMessage, visible: String): String? {
        if (item.profile != profile || item.sessionId != sessionId || item.turnId.isBlank() ||
            item.itemId.isBlank() || item.streaming || item.withdrawn || visible.isBlank() ||
            (!item.publicIntermediate && !item.publicAnswer && !item.terminalReply)) return null
        if ((turnId != null && turnId != item.turnId) || (provider != null && provider != item.provider)) return null
        turnId = item.turnId
        provider = item.provider
        val clean = visible.trim()
        if (item.terminalReply) {
            // The native terminal marker is observed before the successful turn receipt.
            terminal = item.itemId to clean
            return null
        }
        if (spoken.putIfAbsent(item.itemId, clean) != null) return null
        return spoken.values.joinToString("\n")
    }

    fun complete(confirmedText: String): String {
        if (spoken.isEmpty()) return confirmedText
        val prefix = spoken.values.joinToString("\n")
        terminal?.let { (id, text) ->
            // With a real native final ID, preserve distinct same-text messages and
            // never replay an item already sealed and spoken earlier.
            return if (id in spoken) prefix else "$prefix\n$text"
        }
        // Legacy terminal outcomes sometimes join earlier public items into the
        // result itself. Strip only an exact ordered prefix, never arbitrary matches.
        var remaining = confirmedText.trim()
        for (part in spoken.values) {
            if (remaining == part) {
                remaining = ""
                break
            }
            if (!remaining.startsWith(part) ||
                remaining.getOrNull(part.length)?.isWhitespace() != true) break
            remaining = remaining.substring(part.length).trimStart()
        }
        return if (remaining.isBlank()) prefix else "$prefix\n$remaining"
    }
}
