package com.agclio.ui.team

import com.agclio.data.local.AgentPersistentStorage
import org.json.JSONObject

internal data class DotVideoProjectRef(val roomId: String, val profile: String, val planId: String)

internal fun DotVideoAssetRef.toJson(): JSONObject = JSONObject()
    .put("roomId", roomId).put("profile", profile).put("planId", planId)
    .put("assetId", assetId).put("version", version)

internal fun JSONObject.toDotVideoAssetRef(): DotVideoAssetRef? {
    val roomId = optString("roomId")
    val profile = optString("profile")
    val planId = optString("planId")
    val assetId = optString("assetId")
    val version = optInt("version")
    if (roomId.isBlank() || profile.isBlank() || planId.isBlank() || assetId.isBlank() || version < 1) return null
    return DotVideoAssetRef(roomId, profile, planId, assetId, version)
}

internal fun isVideoWorkRoom(mode: TeamDotMode, config: TeamDotConfig): Boolean =
    mode == TeamDotMode.GROUP_CHAT && config.dotWorkProfile == DotWorkProfile.WORK &&
        TeamDotGroupPreset.fromId(config.groupPresetId) == TeamDotGroupPreset.VIDEO_TEAM

internal fun TeamDotController.currentVideoProject(
    roomId: String = convStore.activeThreadId.value,
    profile: String = AgentPersistentStorage.activeProfile(appContext),
): DotVideoProjectRef? {
    return resolveVideoProject(roomId, profile, selectedVideoProject.value, pendingAttachments.value,
        convStore.messagesOfThread(roomId))
}

internal fun resolveVideoProject(
    roomId: String,
    profile: String,
    selected: DotVideoProjectRef?,
    pending: List<TeamDotAttachment>,
    timeline: List<TeamDotThreadItem>,
): DotVideoProjectRef? {
    selected?.takeIf { it.roomId == roomId && it.profile == profile }?.let { return it }
    return (pending.asSequence() + timeline.asReversed().asSequence()
        .filterIsInstance<TeamDotThreadItem.UserBubble>().flatMap { it.attachments.asReversed().asSequence() })
        .firstNotNullOfOrNull { attachment ->
            attachment.videoAsset?.takeIf { it.roomId == roomId && it.profile == profile }
                ?.let { DotVideoProjectRef(roomId, profile, it.planId) }
        }
}

/** Exact native references for every agent, regardless of its model's native video capability. */
internal fun videoAssetPrompt(roomId: String, profile: String, attachments: List<TeamDotAttachment>): String {
    val receipts = attachments.mapNotNull { it.videoAsset }
        .filter { it.roomId == roomId && it.profile == profile }
        .distinctBy { it.planId to it.assetId }
    if (receipts.isEmpty()) return ""
    return buildString {
        appendLine("已导入 Android 视频工程素材（原生资产回执，不是模型已观看的视频）：")
        receipts.forEach { appendLine("- planId=${it.planId} assetId=${it.assetId} version=${it.version}") }
        append("使用 agclio-video 的 video_session / video_inspect / video_plan 按这些标识读取和剪辑；仅依据真实工具结果。")
    }
}
