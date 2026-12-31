package com.agclio.ui.team

/**
 * Metadata for an isolated Team Dot conversation thread.
 * Completely independent from the left-side single-agent developer history drawer
 * and cleanly namespaced away from group-chat modules.
 */
internal data class TeamDotThreadMeta(
    val id: String,
    val title: String,
    val createdAtMs: Long,
    val updatedAtMs: Long,
    val lastPreview: String = "",
    val mode: TeamDotMode = TeamDotMode.COORDINATOR,
    val presetId: String = "",
    val avatarEmoji: String = "",
    val boundBackendConversationIds: Set<String> = emptySet(),
    val boundTeamRootIds: Set<String> = emptySet(),
)

internal fun isDeletableDotGroup(id: String, mode: TeamDotMode): Boolean =
    mode == TeamDotMode.GROUP_CHAT && id.isNotBlank() && id !in setOf(
        TeamDotConversationStore.SOLO_STREAM_ID, TeamDotConversationStore.GROUP_STREAM_ID,
        TeamDotConversationStore.VIDEO_ROOM_ID, TeamDotConversationStore.NOVEL_ROOM_ID,
    )
