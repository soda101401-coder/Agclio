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


/** The room and its selected work mode own memory; routing/public speech do not. */
internal fun TeamDotThreadMeta.memoryDomain(work: DotWorkProfile): com.agclio.data.agent.team.DotMemoryDomain? =
    dotRoomMemoryDomain(id, work)

internal fun dotRoomMemoryDomain(roomId: String, work: DotWorkProfile): com.agclio.data.agent.team.DotMemoryDomain? =
    when {
        roomId == TeamDotConversationStore.NOVEL_ROOM_ID -> null
        roomId == TeamDotConversationStore.VIDEO_ROOM_ID || work == DotWorkProfile.WORK ->
            com.agclio.data.agent.team.DotMemoryDomain.WORK
        else -> com.agclio.data.agent.team.DotMemoryDomain.CHAT
    }

internal fun initialGeneralRoomWorkProfile(
    roomId: String,
    previous: DotWorkProfile,
    selected: DotWorkProfile? = null,
): DotWorkProfile = selected ?: if (roomId == TeamDotConversationStore.GROUP_STREAM_ID) previous else DotWorkProfile.PURE_CHAT


/** Both memory entry and native turns use the same room identity and selected work profile. */
internal fun TeamDotUiState.currentMemoryDomain(): com.agclio.data.agent.team.DotMemoryDomain? =
    dotRoomMemoryDomain(activeThreadId, dotWorkProfile)
