package com.agclio.ui.team

import com.agclio.domain.model.AgentKind

/** A real call is tied to the room and native runtime selected when microphone access succeeds. */
internal data class TeamDotVoiceCallOwner(
    val id: String,
    val roomId: String,
    val agent: AgentKind,
    val modelId: String,
    val displayName: String,
    val profile: String,
    val runtimeId: String,
    val workProfile: DotWorkProfile,
    val slotId: String = id,
) {
    val memberId: String get() = "solo-voice:$slotId"

    fun matches(profile: String, runtimeId: String, roomExists: Boolean): Boolean =
        this.profile == profile && this.runtimeId == runtimeId && roomExists
}

internal fun dotSoloMemberId(agent: AgentKind, call: TeamDotVoiceCallOwner?): String =
    call?.memberId ?: "solo:${agent.name.lowercase()}"

internal fun dotSoloReceiptMatchesCall(receiptCallId: String?, callId: String?): Boolean =
    receiptCallId?.takeIf { it.isNotBlank() } == callId?.takeIf { it.isNotBlank() }
