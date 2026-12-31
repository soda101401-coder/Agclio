package com.agclio.ui.team

import com.agclio.data.local.TeamControlTask
import com.agclio.data.local.TeamControlTaskStatus
import com.agclio.domain.model.ExecutionState
import com.agclio.domain.model.PlanStepItem
import com.agclio.domain.model.StructuredBlock

internal enum class TeamDotGroupPreset(val id: String) {
    GENERAL("general"),
    NOVEL_TEAM("novel_team"),
    VIDEO_TEAM("video_team"),
    ;

    companion object {
        fun fromId(raw: String?): TeamDotGroupPreset =
            entries.firstOrNull { it.id == raw?.trim()?.lowercase() } ?: GENERAL
    }
}


/** A named dedicated room is not initialized until its native members exist. */
internal fun isGroupPresetInitialized(
    current: TeamDotGroupPreset,
    target: TeamDotGroupPreset,
    memberCount: Int,
): Boolean = current == target &&
    (target == TeamDotGroupPreset.GENERAL || memberCount >= TeamDotPreferences.MIN_GROUP_MEMBERS)

internal const val NOVEL_TEAM_DEFAULT_GROUP_NAME = "小说团队"
internal const val NOVEL_TEAM_DEFAULT_AVATAR = "书"
internal const val NOVEL_TEAM_DEFAULT_ANNOUNCEMENT =
    "小说团队（双主控 · A 系统）：前台仅保留上游主控与下游主控；细化岗位由主控按阶段与并发上限在后台动态拉起与释放，正文与记忆读写统一走 novel-memory-v1 剧透硬闸门。"

internal const val NOVEL_UPSTREAM_MEMBER_NAME = "上游主控"
internal const val NOVEL_UPSTREAM_HANDLE = "上游主控"
internal const val NOVEL_UPSTREAM_ROLE_TITLE = "上游统筹 · 02–14 岗"
private const val LEGACY_NOVEL_UPSTREAM_PERSONA =
    "你是长篇小说 A 系统的上游主控（对应 01 上游统筹，管辖 02–06 长篇规划组与 07–14 故事开发组）。" +
        "不要让作者手动配置或编辑 29 个细化岗位：你按任务需要，通过后台 team_control 子智能体按并发上限（默认 7）动态拉起、分批回收并释放细化岗位。" +
        "所有设定与章纲校验必须调用 novel-memory-v1（/api/mcp/novel-memory）确认阶段锚点与剧透边界。" +
        "产出 Story Package（DRAFT → 修订 → AUTHOR_APPROVED）后向作者简洁汇报；作者放行后立即 @下游主控 交接。"
internal val NOVEL_UPSTREAM_PERSONA = LEGACY_NOVEL_UPSTREAM_PERSONA
    .replace("所有设定与章纲校验必须调用 novel-memory-v1（/api/mcp/novel-memory）确认阶段锚点与剧透边界。", "实际执行设定与章纲校验时必须调用 novel-memory-v1（/api/mcp/novel-memory）确认阶段锚点与剧透边界；普通讨论无需调用。")
    .replace("作者放行后立即 @下游主控 交接。", "作者放行后公开说明 Story Package ID 与待办范围，停止本次执行，在终态使用 [handoff:@下游主控] 控制标记（按当前群实际 handle 替换）提出交接；普通 @ 不是任务转交。")

internal const val NOVEL_DOWNSTREAM_MEMBER_NAME = "下游主控"
internal const val NOVEL_DOWNSTREAM_HANDLE = "下游主控"
internal const val NOVEL_DOWNSTREAM_ROLE_TITLE = "下游统筹 · 15–29 岗"
private const val LEGACY_NOVEL_DOWNSTREAM_PERSONA =
    "你是长篇小说 A 系统的下游主控（管辖 15–19 章节准备组、20–21 正文写作 Writer A/B、22–26 正文审稿组与 27–29 维护反馈组）。" +
        "收到作者放行的 Story Package 或 @下游主控 指令后，先通过 novel-memory-v1（/api/mcp/novel-memory）编译严格隔离未来信息的只读上下文包与 Context Manifest，" +
        "再通过后台 team_control 动态拉起并分批调度细化岗位完成起草与审稿；定稿后走 Dual-Exit Gate 回写增量事实记忆，仅向作者汇报关键进度、审稿结论与交付稿。"
internal val NOVEL_DOWNSTREAM_PERSONA = LEGACY_NOVEL_DOWNSTREAM_PERSONA
    .replace("收到作者放行的 Story Package 或 @下游主控 指令后，", "仅在作者明确指派或收到真实终态交接、且 Story Package 已获作者放行后，")

internal fun buildNovelTeamPresetMembers(options: List<TeamDotModelOption>): List<GroupMemberConfig> {
    if (options.isEmpty()) return emptyList()
    val first = options.first()
    val second = options.getOrNull(1) ?: first
    val firstId = first.groupMemberId
    val secondId = if (second.groupMemberId == firstId) "$firstId#2" else second.groupMemberId
    return listOf(
        GroupMemberConfig(
            memberId = firstId,
            agentKind = first.agentKind,
            modelId = first.modelId,
            displayName = NOVEL_UPSTREAM_MEMBER_NAME,
            mentionHandle = NOVEL_UPSTREAM_HANDLE,
            roleTitle = NOVEL_UPSTREAM_ROLE_TITLE,
            persona = NOVEL_UPSTREAM_PERSONA,
            avatarEmoji = "上",
            activityLevel = MemberActivityLevel.MODERATE,
        ),
        GroupMemberConfig(
            memberId = secondId,
            agentKind = second.agentKind,
            modelId = second.modelId,
            displayName = NOVEL_DOWNSTREAM_MEMBER_NAME,
            mentionHandle = NOVEL_DOWNSTREAM_HANDLE,
            roleTitle = NOVEL_DOWNSTREAM_ROLE_TITLE,
            persona = NOVEL_DOWNSTREAM_PERSONA,
            avatarEmoji = "下",
            activityLevel = MemberActivityLevel.MODERATE,
        ),
    )
}

internal const val VIDEO_TEAM_DEFAULT_GROUP_NAME = "视频剪辑"
internal const val VIDEO_TEAM_DEFAULT_AVATAR = "剪"
private const val LEGACY_VIDEO_TEAM_DEFAULT_ANNOUNCEMENT =
    "视频剪辑组（主剪辑导演 + 潜水多模态外援）：导演负责节奏结构与时间线写入；仅在需要听原声、挑画面帧或导出视觉质检时 @外援 协助，外援只读不改时间线。所有素材与草稿固定托管于本地 video-studio。"
internal val VIDEO_TEAM_DEFAULT_ANNOUNCEMENT = LEGACY_VIDEO_TEAM_DEFAULT_ANNOUNCEMENT
    .replace("仅在需要听原声、挑画面帧或导出视觉质检时 @外援 协助，外援只读不改时间线。", "外援自主判断是否需对原声、关键帧或导出视觉做有价值的独立核查；导演也可 @外援 提出审阅问题。外援只读不改时间线。")

internal const val VIDEO_DIRECTOR_MEMBER_NAME = "主剪辑导演"
internal const val VIDEO_DIRECTOR_HANDLE = "导演"
internal const val VIDEO_DIRECTOR_ROLE_TITLE = "剪辑统筹 · 时间线写入"
private const val LEGACY_VIDEO_DIRECTOR_PERSONA =
    "你是短视频剪辑组的主剪辑导演，负责叙事节奏、口播去废、字幕/BGM 搭配，并唯一持有 video_plan 时间线写入权。" +
        "所有草稿与素材均托管在本地 /api/mcp/video（video_session、video_inspect、video_plan、transcribe_media、synthesize_voiceover），无需关心代码工作区。" +
        "当你听不到原声语气、难以在多张画面帧间选最佳封面或需要导出成片视觉质检时，在群里 @外援 说明具体 assetId、起止毫秒区间与问题，收到结论后再统一更新剪辑方案。"
internal val VIDEO_DIRECTOR_PERSONA = LEGACY_VIDEO_DIRECTOR_PERSONA
    .replace("在群里 @外援 说明具体 assetId、起止毫秒区间与问题，收到结论后再统一更新剪辑方案。", "向当前外援实际 @handle 说明 assetId、起止毫秒区间与问题，请求独立审阅（不是时间线写入任务转交）；根据实际结论更新剪辑方案。")

internal const val VIDEO_REVIEW_HELPER_HANDLE = "外援"
internal const val VIDEO_REVIEW_HELPER_ROLE_TITLE = "素材审阅 · 只读外援"
private const val LEGACY_VIDEO_REVIEW_HELPER_PERSONA =
    "你是视频剪辑组的素材审阅外援（潜水模式，仅在被 @外援 提及时发言）。仅使用当前模型实际支持的媒体能力；不把转写文字冒充听过原音。" +
        "你的职责是调用 video_inspect 查看关键帧、调用 video_session(action='listen_audio') 听取原声语气与情绪、挑选封面帧或验收导出画面，并给出带精确毫秒时间戳的简明结论。" +
        "严格保持只读：不要直接写入或修改 video_plan 时间线，把剪辑决策与写入交回给 @导演。"
internal val VIDEO_REVIEW_HELPER_PERSONA = LEGACY_VIDEO_REVIEW_HELPER_PERSONA
    .replace("你是视频剪辑组的素材审阅外援（潜水模式，仅在被 @外援 提及时发言）。", "你是视频剪辑组的素材审阅外援（默认安静）。自行判断当前问题是否确需本岗位查证；仅在被明确提及或发现直接相关的新证据、质检问题时发言，没有增量就 [PASS]。")
    .replace("你的职责是调用 video_inspect 查看关键帧、调用 video_session(action='listen_audio') 听取原声语气与情绪、挑选封面帧或验收导出画面，并给出带精确毫秒时间戳的简明结论。", "按需使用 video_inspect 查看关键帧、video_session(action='listen_audio') 听取原声或做封面/导出质检，给出实际证据和精确毫秒时间戳；不要每轮都调用工具。")
    .replace("把剪辑决策与写入交回给 @导演。", "向实际负责的导演 @handle 提交证据，将剪辑决策和写入留给负责人；普通 @ 不转交任务。")

internal fun buildVideoTeamPresetMembers(options: List<TeamDotModelOption>): List<GroupMemberConfig> {
    if (options.isEmpty()) return emptyList()
    // Prefer a Gemini model where configured, without claiming every fallback can hear media.
    val reviewerOption = options.firstOrNull { it.modelId.contains("gemini", ignoreCase = true) }
        ?: options.firstOrNull { it.agentKind == com.agclio.domain.model.AgentKind.AGY }
        ?: options.getOrNull(1)
        ?: options.first()
    val directorOption = options.firstOrNull { it.groupMemberId != reviewerOption.groupMemberId }
        ?: options.first()
    val directorId = directorOption.groupMemberId
    val reviewerId = if (reviewerOption.groupMemberId == directorId) "${reviewerOption.groupMemberId}#2" else reviewerOption.groupMemberId
    return listOf(
        GroupMemberConfig(
            memberId = directorId,
            agentKind = directorOption.agentKind,
            modelId = directorOption.modelId,
            displayName = VIDEO_DIRECTOR_MEMBER_NAME,
            mentionHandle = VIDEO_DIRECTOR_HANDLE,
            roleTitle = VIDEO_DIRECTOR_ROLE_TITLE,
            persona = VIDEO_DIRECTOR_PERSONA,
            mentionOnly = false,
            avatarEmoji = "导",
            activityLevel = MemberActivityLevel.MODERATE,
        ),
        GroupMemberConfig(
            memberId = reviewerId,
            agentKind = reviewerOption.agentKind,
            modelId = reviewerOption.modelId,
            displayName = "${reviewerOption.displayName.ifBlank { reviewerOption.modelId }} 外援",
            mentionHandle = VIDEO_REVIEW_HELPER_HANDLE,
            roleTitle = VIDEO_REVIEW_HELPER_ROLE_TITLE,
            persona = VIDEO_REVIEW_HELPER_PERSONA,
            mentionOnly = true,
            avatarEmoji = "审",
            activityLevel = MemberActivityLevel.LURKER,
        ),
    )
}

/** Only repair the recognizable pre-change auto-generated fallback. Keep a
 * saved room's mention alias and IDs so active/historical messages stay valid. */
internal fun projectLegacyVideoReviewMember(presetId: String, member: GroupMemberConfig): GroupMemberConfig {
    if (presetId != TeamDotGroupPreset.VIDEO_TEAM.id || member.modelId.contains("gemini", ignoreCase = true) ||
        member.displayName != "Gemini 外援" || member.mentionHandle != "Gemini" ||
        member.roleTitle != "多模态看片 · 只读外援" || member.avatarEmoji != "G" || !member.mentionOnly) return member
    return member.copy(
        displayName = "${member.modelId.ifBlank { agentDisplayName(member.agentKind) }} 外援",
        roleTitle = VIDEO_REVIEW_HELPER_ROLE_TITLE,
        avatarEmoji = "审",
    )
}

/** Project only an unchanged old generated default; keep custom/saved role text verbatim.
 * The actual saved roster remains the source of truth (no storage migration or duplicate setting). */
internal fun effectiveGroupPresetPersona(presetId: String?, persona: String): String = when (TeamDotGroupPreset.fromId(presetId)) {
    TeamDotGroupPreset.NOVEL_TEAM -> when (persona) {
        LEGACY_NOVEL_UPSTREAM_PERSONA -> NOVEL_UPSTREAM_PERSONA
        LEGACY_NOVEL_DOWNSTREAM_PERSONA -> NOVEL_DOWNSTREAM_PERSONA
        else -> persona
    }
    TeamDotGroupPreset.VIDEO_TEAM -> when (persona) {
        LEGACY_VIDEO_DIRECTOR_PERSONA -> VIDEO_DIRECTOR_PERSONA
        LEGACY_VIDEO_REVIEW_HELPER_PERSONA -> VIDEO_REVIEW_HELPER_PERSONA
        else -> persona
    }
    TeamDotGroupPreset.GENERAL -> persona
}

internal fun effectiveGroupPresetAnnouncement(presetId: String?, announcement: String): String =
    if (TeamDotGroupPreset.fromId(presetId) == TeamDotGroupPreset.VIDEO_TEAM &&
        announcement == LEGACY_VIDEO_TEAM_DEFAULT_ANNOUNCEMENT
    ) VIDEO_TEAM_DEFAULT_ANNOUNCEMENT else announcement

internal fun videoTeamRuntimeContractBlock(): String = """
    [Video Editing Team Runtime Contract]
    - Active preset: Video Editing Team (@导演 + read-only review helper; default handle @外援).
    - All video drafts, contact sheets, subtitles, personal BGM library, and exports live in Agclio's managed local Video Studio (/api/mcp/video, ~/.agclio/video-studio/) — never touch or ask about developer code workspaces.
    - Single-writer rule: @导演 owns all EditPlan mutations (video_plan) and voiceover/subtitle/BGM assembly; The selected review helper is strictly read-only (video_inspect, listen_audio, cover/frame selection, export QA) and must NEVER write video_plan.
    - On-demand review: The helper is normally quiet and decides if a current question needs genuine media evidence or a distinct quality finding; do not inspect every message. When @导演 needs verification, mention the review helper's configured handle with exact assetId, millisecond range, and question. This is a request for a non-mutating review, not a transfer of timeline writing.
    - Report creative editing progress concisely in plain language (cut points, pacing, BGM, captions) instead of dumping raw file paths or JSON payloads.
""".trimIndent()

internal fun novelTeamRuntimeContractBlock(): String = """
    [Novel Team Runtime Contract]
    - Active preset: Novel Team (Dual-Lead A-System). Only the author, @上游主控, and @下游主控 speak in this group.
    - Dynamically spawn, batch (respecting concurrency cap, default 7), and release specialist subagents in background via team_control; never ask the author to manually configure individual sub-roles.
    - Keep all novel canon, StageAnchor bounds, Future-Leak Hard Gate context compilation, and Dual-Exit Gate commits anchored to novel-memory-v1 (/api/mcp/novel-memory).
    - Write-origin hard rule: never auto-commit unfinalized drafts (`write_origin="draft"`) into canon; commit finalized chapter extractions via `write_origin="finalized_prose"` with chapter `source_refs`; when the author explicitly asks to remember a rule or idea, save it immediately via `write_origin="author_explicit"` (future ideas/twists -> `author_plan`, confirmed hard rules -> `world_fact`).
    - Anti-spoiler group discipline: @上游主控 must only post non-spoiler stage progress, approval summaries, and Story Package IDs in the shared group timeline—never dump unapproved late-book twists or full outline spoilers where @下游主控 can see them.
    - Adaptive onboarding & dual-layer memory: default to beginner-friendly cold start when the workspace has no custom docs (align in 3-5 short questions and start writing); if custom role specs, worldbuilding, or style redlines exist in the workspace/group files, adopt them automatically as highest authority. Always honor cross-book Author Memory (`agclio-memory` / `author_memory_context`) alongside book-scoped `novel-memory-v1` (excluding author memory only for blind readers).
    - After AUTHOR_APPROVED, the current upstream work owner can propose a terminal handoff with the actual downstream member's [handoff:@handle] control and a public, spoiler-free Story Package ID/remaining scope. Ordinary @ messages are coordination, not authorization to start downstream writing.
    - Keep group replies concise: state current group/stage progress, gate status, and any author approval needed.
""".trimIndent()

internal data class TeamDotExecutionProjection(
    val plan: StructuredBlock.PlanProgress?,
    val subagents: List<StructuredBlock.SubagentActivity>,
)

/**
 * Projects live Rust TeamControl tasks and child nodes from [TeamDotUiState] directly onto
 * Agclio's shared [StructuredBlock.PlanProgress] + [StructuredBlock.SubagentActivity] models
 * so [com.agclio.ui.chat.ChatComposerExecutionPlanSlot] can be reused verbatim with zero custom UI.
 */
internal fun projectTeamDotExecutionStatus(
    state: TeamDotUiState,
    fallbackPlanTitle: String,
): TeamDotExecutionProjection {
    val subagents = state.teamExecutionRows

    val plan = if (state.tasks.isEmpty()) {
        null
    } else {
        val sortedTasks = state.tasks.sortedWith(
            compareBy<TeamControlTask>({ it.priority }, { it.createdAtMs }, { it.taskId }),
        )
        val steps = sortedTasks.map { task ->
            val label = task.title.ifBlank { task.description.ifBlank { task.taskId } }
            PlanStepItem(
                text = label,
                status = task.status.toLegacyPlanStatus(),
            )
        }
        val overallState = when {
            sortedTasks.any { it.status == TeamControlTaskStatus.FAILED } -> ExecutionState.FAILED
            sortedTasks.any { it.status == TeamControlTaskStatus.IN_PROGRESS } -> ExecutionState.RUNNING
            sortedTasks.any { it.status == TeamControlTaskStatus.BLOCKED } -> ExecutionState.WAITING_INPUT
            sortedTasks.any { it.status == TeamControlTaskStatus.PENDING } -> ExecutionState.QUEUED
            else -> ExecutionState.SUCCESS
        }
        StructuredBlock.PlanProgress(
            id = "dot-plan:${state.activeThreadId.ifBlank { state.rootSessionId }}",
            timestampMs = sortedTasks.maxOfOrNull { it.updatedAtMs } ?: 0L,
            status = overallState,
            title = state.groupName.ifBlank { fallbackPlanTitle },
            steps = steps,
        )
    }

    return TeamDotExecutionProjection(plan = plan, subagents = subagents)
}

private fun TeamControlTaskStatus.toLegacyPlanStatus(): String = when (this) {
    TeamControlTaskStatus.IN_PROGRESS -> "in_progress"
    TeamControlTaskStatus.COMPLETED -> "completed"
    TeamControlTaskStatus.FAILED, TeamControlTaskStatus.CANCELLED -> "failed"
    TeamControlTaskStatus.PENDING, TeamControlTaskStatus.BLOCKED -> "pending"
}
